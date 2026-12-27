package com.xbleey.goldpricealert;

import com.xbleey.goldpricealert.model.GoldApiResponse;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

class GoldApiResponseIntegrationTest {

    @Test
    void shouldFetchAndMapGoldApiResponse() throws IOException {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/json")
                    .setBody("""
                            {"name":"gold","price":1934.56,"symbol":"XAU","updatedAt":"2026-01-05T11:59:00Z","updatedAtReadable":"2026-01-05 11:59:00"}
                            """));
            OkHttpClient client = new OkHttpClient();
            ObjectMapper objectMapper = JsonMapper.builder().build();
            Request request = new Request.Builder()
                    .url(server.url("/price/XAU"))
                    .get()
                    .build();

            try (Response httpResponse = client.newCall(request).execute()) {
                assertThat(httpResponse.isSuccessful()).isTrue();
                assertThat(httpResponse.body()).isNotNull();
                GoldApiResponse response = objectMapper.readValue(
                        httpResponse.body().byteStream(),
                        GoldApiResponse.class
                );

                assertThat(response).isNotNull();
                assertThat(response.name()).isEqualTo("gold");
                assertThat(response.symbol()).isEqualTo("XAU");
                assertThat(response.price()).isEqualByComparingTo("1934.56");
                assertThat(response.updatedAt()).isNotNull();
                assertThat(response.updatedAtReadable()).isEqualTo("2026-01-05 11:59:00");
            }
        }
    }
}
