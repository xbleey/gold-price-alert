package com.xbleey.goldpricealert.controller;

import com.xbleey.goldpricealert.model.GoldApiResponse;
import com.xbleey.goldpricealert.model.GoldPriceSnapshot;
import com.xbleey.goldpricealert.service.GoldAlertEmailService;
import com.xbleey.goldpricealert.service.GoldAlertLevelConfig;
import com.xbleey.goldpricealert.service.GoldAlertLevelConfigStore;
import com.xbleey.goldpricealert.service.GoldAlertMessage;
import com.xbleey.goldpricealert.service.GoldMailRecipientService;
import com.xbleey.goldpricealert.service.GoldPriceHistory;
import com.xbleey.goldpricealert.support.InMemoryGoldPriceSnapshotStore;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TestControllerTest {

    @Test
    void sendTestEmailUsesOldestSnapshotAsBaselineAndNewestAsLatest() {
        Instant olderTime = Instant.parse("2026-05-01T09:00:00Z");
        Instant newerTime = Instant.parse("2026-05-01T10:00:00Z");
        GoldPriceHistory history = new GoldPriceHistory(new InMemoryGoldPriceSnapshotStore());
        history.add(new GoldPriceSnapshot(olderTime, new GoldApiResponse("gold", new BigDecimal("3000.00"), "XAU", olderTime, "old")));
        history.add(new GoldPriceSnapshot(newerTime, new GoldApiResponse("gold", new BigDecimal("3060.00"), "XAU", newerTime, "new")));

        GoldAlertEmailService emailService = mock(GoldAlertEmailService.class);
        GoldMailRecipientService recipientService = mock(GoldMailRecipientService.class);
        when(recipientService.listEnabledEmails()).thenReturn(List.of("a@example.com"));
        GoldAlertLevelConfigStore levelConfigStore = mock(GoldAlertLevelConfigStore.class);
        when(levelConfigStore.findLevel("P4")).thenReturn(Optional.of(
                new GoldAlertLevelConfig("P4", 4, new BigDecimal("1.00"), 60, 5, true)
        ));

        TestController controller = new TestController(
                emailService,
                recipientService,
                history,
                levelConfigStore,
                Clock.fixed(newerTime, ZoneOffset.UTC)
        );

        ResponseEntity<Map<String, Object>> response = controller.sendTestEmail();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("status", "ok");
        assertThat((BigDecimal) response.getBody().get("baselinePrice")).isEqualByComparingTo("3000.00");
        assertThat((BigDecimal) response.getBody().get("latestPrice")).isEqualByComparingTo("3060.00");
        assertThat((BigDecimal) response.getBody().get("changePercent")).isEqualByComparingTo("2.0");

        ArgumentCaptor<GoldAlertMessage> captor = ArgumentCaptor.forClass(GoldAlertMessage.class);
        verify(emailService).notifyAlert(captor.capture());
        assertThat(captor.getValue().baselinePrice()).isEqualByComparingTo("3000.00");
        assertThat(captor.getValue().latestPrice()).isEqualByComparingTo("3060.00");
        assertThat(captor.getValue().changePercent()).isPositive();
        assertThat(captor.getValue().alertTime()).isEqualTo(newerTime);
    }
}
