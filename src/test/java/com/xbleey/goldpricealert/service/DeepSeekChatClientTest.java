package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.config.AiChatProperties;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DeepSeekChatClientTest {

    private final ObjectMapper objectMapper = JsonMapper.builder().build();
    private MockWebServer server;

    @BeforeEach
    void setUp() throws IOException {
        server = new MockWebServer();
        server.start();
    }

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
    }

    @Test
    void chatSendsDeepSeekRequestAndParsesResponse() throws Exception {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {
                          "choices": [
                            {"finish_reason": "stop", "message": {"content": "黄金回答"}}
                          ],
                          "usage": {"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15}
                        }
                        """));
        DeepSeekChatClient client = newClient("disabled");

        DeepSeekChatClient.ChatResult result = client.chat(List.of(
                new DeepSeekChatClient.Message("system", "system prompt"),
                new DeepSeekChatClient.Message("user", "hello")
        ));

        assertThat(result.content()).isEqualTo("黄金回答");
        assertThat(result.finishReason()).isEqualTo("stop");
        assertThat(result.usage().totalTokens()).isEqualTo(15);

        RecordedRequest request = server.takeRequest();
        assertThat(request.getHeader("Authorization")).isEqualTo("Bearer test-key");
        JsonNode body = objectMapper.readTree(request.getBody().readUtf8());
        assertThat(body.path("model").asString()).isEqualTo("deepseek-v4-flash");
        assertThat(body.path("stream").asBoolean()).isFalse();
        assertThat(body.path("thinking").path("type").asString()).isEqualTo("disabled");
        assertThat(body.has("temperature")).isTrue();
        assertThat(body.path("messages").size()).isEqualTo(2);
    }

    @Test
    void chatOmitsTemperatureWhenThinkingEnabled() throws Exception {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"choices":[{"finish_reason":"stop","message":{"content":"ok"}}]}
                        """));
        DeepSeekChatClient client = newClient("enabled");

        client.chat(List.of(new DeepSeekChatClient.Message("user", "hello")));

        RecordedRequest request = server.takeRequest();
        JsonNode body = objectMapper.readTree(request.getBody().readUtf8());
        assertThat(body.path("thinking").path("type").asString()).isEqualTo("enabled");
        assertThat(body.has("temperature")).isFalse();
    }

    @Test
    void chatClassifiesMalformedJsonAsBadGatewayAnd502AsUnavailable() {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("not-json"));
        server.enqueue(new MockResponse().setResponseCode(502).setBody("{\"error\":\"bad gateway\"}"));
        DeepSeekChatClient client = newClient("disabled");

        assertThatThrownBy(() -> client.chat(List.of(new DeepSeekChatClient.Message("user", "hi"))))
                .isInstanceOf(AiChatException.class)
                .satisfies(ex -> assertThat(((AiChatException) ex).httpStatus()).isEqualTo(HttpStatus.BAD_GATEWAY));

        assertThatThrownBy(() -> client.chat(List.of(new DeepSeekChatClient.Message("user", "hi"))))
                .isInstanceOf(AiChatException.class)
                .satisfies(ex -> assertThat(((AiChatException) ex).httpStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    @Test
    void streamChatForwardsDeltasAndParsesFinalUsage() throws Exception {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("""
                        data: {"choices":[{"delta":{"content":"你"},"finish_reason":null}],"usage":null}

                        data: {"choices":[{"delta":{"content":"好"},"finish_reason":null}],"usage":null}

                        data: {"choices":[{"delta":{},"finish_reason":"stop"}],"usage":null}

                        data: {"choices":[],"usage":{"prompt_tokens":4,"completion_tokens":5,"total_tokens":9}}

                        data: [DONE]

                        """));
        DeepSeekChatClient client = newClient("disabled");
        List<String> deltas = new ArrayList<>();

        DeepSeekChatClient.ChatResult result = client.streamChat(
                List.of(new DeepSeekChatClient.Message("user", "hello")),
                deltas::add
        );

        assertThat(deltas).containsExactly("你", "好");
        assertThat(result.content()).isEqualTo("你好");
        assertThat(result.finishReason()).isEqualTo("stop");
        assertThat(result.usage().promptTokens()).isEqualTo(4);
        assertThat(result.usage().completionTokens()).isEqualTo(5);
        assertThat(result.usage().totalTokens()).isEqualTo(9);

        RecordedRequest request = server.takeRequest();
        JsonNode body = objectMapper.readTree(request.getBody().readUtf8());
        assertThat(body.path("stream").asBoolean()).isTrue();
        assertThat(body.path("stream_options").path("include_usage").asBoolean()).isTrue();
    }

    @Test
    void streamChatRejectsPrematureEofWithoutDoneOrFinishReason() {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("""
                        data: {"choices":[{"delta":{"content":"截断"},"finish_reason":null}]}

                        """));
        DeepSeekChatClient client = newClient("disabled");

        assertThatThrownBy(() -> client.streamChat(
                List.of(new DeepSeekChatClient.Message("user", "hello")),
                delta -> {}
        ))
                .isInstanceOf(AiChatException.class)
                .satisfies(ex -> assertThat(((AiChatException) ex).httpStatus()).isEqualTo(HttpStatus.BAD_GATEWAY));
    }

    @Test
    void streamChatClassifiesClientDisconnectSeparatelyFromUpstreamError() {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("""
                        data: {"choices":[{"delta":{"content":"你"},"finish_reason":null}]}

                        data: [DONE]

                        """));
        DeepSeekChatClient client = newClient("disabled");

        assertThatThrownBy(() -> client.streamChat(
                List.of(new DeepSeekChatClient.Message("user", "hello")),
                delta -> {
                    throw new IOException("Broken pipe");
                }
        )).isInstanceOf(DeepSeekChatClient.StreamCancelledException.class);
    }

    private DeepSeekChatClient newClient(String thinking) {
        AiChatProperties properties = new AiChatProperties();
        properties.setApiUrl(server.url("/chat/completions").uri());
        properties.setApiKey("test-key");
        properties.setThinking(thinking);
        properties.setTimeout(Duration.ofSeconds(5));
        return new DeepSeekChatClient(new OkHttpClient(), objectMapper, properties);
    }
}
