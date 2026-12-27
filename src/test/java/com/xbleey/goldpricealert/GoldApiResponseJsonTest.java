package com.xbleey.goldpricealert;

import com.xbleey.goldpricealert.model.GoldApiResponse;
import com.xbleey.goldpricealert.model.GoldPriceSnapshot;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class GoldApiResponseJsonTest {

    private final ObjectMapper mapper = JsonMapper.builder().build();

    @Test
    void shouldDeserializeGoldApiResponseJson() {
        String json = """
                {
                  "name": "Gold",
                  "price": 5095.0,
                  "symbol": "XAU",
                  "updatedAt": "2026-01-30T14:41:02Z",
                  "updatedAtReadable": "a few seconds ago"
                }
                """;

        GoldApiResponse response = mapper.readValue(json, GoldApiResponse.class);

        assertThat(response.name()).isEqualTo("Gold");
        assertThat(response.price()).isEqualByComparingTo("5095.0");
        assertThat(response.symbol()).isEqualTo("XAU");
        assertThat(response.updatedAt()).isEqualTo(Instant.parse("2026-01-30T14:41:02Z"));
        assertThat(response.updatedAtReadable()).isEqualTo("a few seconds ago");
    }

    @Test
    void snapshotJsonDoesNotDuplicateResponseObjectOrExposeId() {
        Instant now = Instant.parse("2026-01-30T14:41:02Z");
        GoldPriceSnapshot snapshot = new GoldPriceSnapshot(
                now,
                new GoldApiResponse("Gold", new BigDecimal("5095.00"), "XAU/USD", now, "just now")
        );
        snapshot.setId(42L);

        JsonNode tree = mapper.readTree(mapper.writeValueAsString(snapshot));

        assertThat(tree.has("id")).isFalse();
        assertThat(tree.has("response")).isFalse();
        assertThat(tree.path("price").decimalValue()).isEqualByComparingTo("5095.00");
        assertThat(tree.path("symbol").asString()).isEqualTo("XAU/USD");
        assertThat(tree.path("fetchedAt").asString()).isEqualTo("2026-01-30T14:41:02Z");
    }
}
