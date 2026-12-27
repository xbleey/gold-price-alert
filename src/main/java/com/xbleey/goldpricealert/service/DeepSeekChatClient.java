package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.config.AiChatProperties;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;

@Component
public class DeepSeekChatClient {

    private static final Logger log = LoggerFactory.getLogger(DeepSeekChatClient.class);
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final int MAX_ERROR_BODY_LOG_LENGTH = 512;

    private final OkHttpClient okHttpClient;
    private final ObjectMapper objectMapper;
    private final AiChatProperties properties;

    public DeepSeekChatClient(OkHttpClient okHttpClient, ObjectMapper objectMapper, AiChatProperties properties) {
        this.okHttpClient = okHttpClient;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    public ChatResult chat(List<Message> messages) {
        Request request = buildRequest(messages, false);
        Call call = client().newCall(request);
        try (Response response = call.execute()) {
            ensureSuccessful(response);
            ResponseBody body = response.body();
            if (body == null) {
                throw AiChatException.upstreamError("DeepSeek API returned empty response body", null);
            }
            JsonNode root = objectMapper.readTree(body.byteStream());
            JsonNode choice = firstChoice(root);
            String content = textOrEmpty(choice.path("message").path("content"));
            return new ChatResult(
                    content,
                    textOrNull(choice.path("finish_reason")),
                    parseUsage(root.path("usage"))
            );
        } catch (AiChatException ex) {
            throw ex;
        } catch (JacksonException ex) {
            throw AiChatException.upstreamError("failed to parse DeepSeek API response", ex);
        } catch (IOException ex) {
            throw AiChatException.upstreamUnavailable("failed to call DeepSeek API", ex);
        }
    }

    public ChatResult streamChat(List<Message> messages, StreamDeltaHandler deltaHandler) {
        return streamChat(messages, deltaHandler, null);
    }

    public ChatResult streamChat(
            List<Message> messages,
            StreamDeltaHandler deltaHandler,
            Consumer<Call> callRegistrar
    ) {
        Request request = buildRequest(messages, true);
        StringBuilder content = new StringBuilder();
        String finishReason = null;
        Usage usage = null;
        boolean doneReceived = false;
        Call call = client().newCall(request);
        if (callRegistrar != null) {
            callRegistrar.accept(call);
        }
        try (Response response = call.execute()) {
            ensureSuccessful(response);
            ResponseBody body = response.body();
            if (body == null) {
                throw AiChatException.upstreamError("DeepSeek API returned empty response body", null);
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(body.byteStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (call.isCanceled()) {
                        throw new StreamCancelledException("DeepSeek stream cancelled");
                    }
                    String payload = parseDataLine(line);
                    if (payload == null) {
                        continue;
                    }
                    if ("[DONE]".equals(payload)) {
                        doneReceived = true;
                        break;
                    }
                    JsonNode root = objectMapper.readTree(payload);
                    Usage eventUsage = parseUsage(root.path("usage"));
                    if (eventUsage != null) {
                        usage = eventUsage;
                    }
                    JsonNode choices = root.path("choices");
                    if (!choices.isArray() || choices.isEmpty()) {
                        continue;
                    }
                    JsonNode choice = choices.get(0);
                    String eventFinishReason = textOrNull(choice.path("finish_reason"));
                    if (eventFinishReason != null) {
                        finishReason = eventFinishReason;
                    }
                    String delta = textOrNull(choice.path("delta").path("content"));
                    if (delta != null && !delta.isEmpty()) {
                        content.append(delta);
                        try {
                            deltaHandler.onDelta(delta);
                        } catch (IOException ex) {
                            call.cancel();
                            throw new StreamCancelledException("SSE client disconnected during streaming", ex);
                        }
                    }
                }
            }
            if (!doneReceived && finishReason == null) {
                throw AiChatException.upstreamError("DeepSeek API stream terminated prematurely without completion", null);
            }
            return new ChatResult(content.toString(), finishReason, usage);
        } catch (AiChatException | StreamCancelledException ex) {
            throw ex;
        } catch (JacksonException ex) {
            throw AiChatException.upstreamError("failed to parse DeepSeek API stream payload", ex);
        } catch (IOException ex) {
            if (call.isCanceled()) {
                throw new StreamCancelledException("DeepSeek stream cancelled", ex);
            }
            throw AiChatException.upstreamUnavailable("failed to call DeepSeek API", ex);
        }
    }

    private Request buildRequest(List<Message> messages, boolean stream) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("model", properties.getModel());
        ArrayNode messageNodes = root.putArray("messages");
        for (Message message : messages) {
            ObjectNode messageNode = messageNodes.addObject();
            messageNode.put("role", message.role());
            messageNode.put("content", message.content());
        }
        String thinkingMode = properties.getThinking();
        root.putObject("thinking").put("type", thinkingMode);
        if (!"enabled".equalsIgnoreCase(thinkingMode)) {
            root.put("temperature", properties.getTemperature());
        }
        root.put("max_tokens", properties.getMaxTokens());
        root.put("stream", stream);
        if (stream) {
            root.putObject("stream_options").put("include_usage", true);
        }

        RequestBody body = RequestBody.create(root.toString(), JSON);
        return new Request.Builder()
                .url(properties.getApiUrl().toString())
                .header("Authorization", "Bearer " + properties.apiKeyValue())
                .header("Content-Type", "application/json")
                .post(body)
                .build();
    }

    private OkHttpClient client() {
        return okHttpClient.newBuilder()
                .callTimeout(properties.getTimeout())
                .readTimeout(properties.getTimeout())
                .build();
    }

    private void ensureSuccessful(Response response) {
        if (response.isSuccessful()) {
            return;
        }
        int code = response.code();
        String errorBody = readTruncatedErrorBody(response.body());
        if (errorBody != null && !errorBody.isBlank()) {
            log.warn("DeepSeek API error response: status={} body={}", code, errorBody);
        } else {
            log.warn("DeepSeek API error response: status={}", code);
        }
        String message = "DeepSeek API returned HTTP status " + code;
        if (code == 429 || code == 500 || code == 502 || code == 503 || code == 504) {
            throw AiChatException.upstreamUnavailable(message, null);
        }
        throw AiChatException.upstreamError(message, null);
    }

    private String readTruncatedErrorBody(ResponseBody body) {
        if (body == null) {
            return null;
        }
        try {
            String raw = body.string();
            if (raw.isBlank()) {
                return null;
            }
            String oneLine = raw.replaceAll("\\s+", " ").trim();
            if (oneLine.length() <= MAX_ERROR_BODY_LOG_LENGTH) {
                return oneLine;
            }
            return oneLine.substring(0, MAX_ERROR_BODY_LOG_LENGTH) + "...";
        } catch (IOException ex) {
            return null;
        }
    }

    private JsonNode firstChoice(JsonNode root) {
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            throw AiChatException.upstreamError("DeepSeek API response missing choices", null);
        }
        return choices.get(0);
    }

    private Usage parseUsage(JsonNode usageNode) {
        if (usageNode == null || usageNode.isMissingNode() || usageNode.isNull()) {
            return null;
        }
        return new Usage(
                intOrNull(usageNode.path("prompt_tokens")),
                intOrNull(usageNode.path("completion_tokens")),
                intOrNull(usageNode.path("total_tokens"))
        );
    }

    private Integer intOrNull(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        return node.asInt();
    }

    private String textOrEmpty(JsonNode node) {
        String value = textOrNull(node);
        return value == null ? "" : value;
    }

    private String textOrNull(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        return node.asString();
    }

    private String parseDataLine(String line) {
        if (line == null) {
            return null;
        }
        String trimmed = line.trim();
        if (!trimmed.startsWith("data:")) {
            return null;
        }
        return trimmed.substring("data:".length()).trim();
    }

    public record Message(String role, String content) {
    }

    public record Usage(Integer promptTokens, Integer completionTokens, Integer totalTokens) {
    }

    public record ChatResult(String content, String finishReason, Usage usage) {
    }

    @FunctionalInterface
    public interface StreamDeltaHandler {
        void onDelta(String content) throws IOException;
    }

    public static class StreamCancelledException extends RuntimeException {

        public StreamCancelledException(String message) {
            super(message);
        }

        public StreamCancelledException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
