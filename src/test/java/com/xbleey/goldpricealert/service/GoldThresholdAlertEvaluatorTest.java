package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.enums.GoldThresholdDirection;
import com.xbleey.goldpricealert.model.GoldApiResponse;
import com.xbleey.goldpricealert.model.GoldPriceSnapshot;
import com.xbleey.goldpricealert.support.InMemoryGoldPriceSnapshotStore;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GoldThresholdAlertEvaluatorTest {

    private static final Instant T0 = Instant.parse("2026-05-01T10:00:00Z");

    @Test
    void triggersUpWhenCrossingFromBelowToExactThreshold() {
        GoldPriceHistory history = new GoldPriceHistory(new InMemoryGoldPriceSnapshotStore());
        GoldThresholdStore thresholdStore = mock(GoldThresholdStore.class);
        GoldThresholdAlertScheduler scheduler = mock(GoldThresholdAlertScheduler.class);
        when(thresholdStore.getThreshold()).thenReturn(Optional.of(new BigDecimal("3000.00")));
        when(thresholdStore.markTriggered(any(), any())).thenReturn(true);

        GoldPriceSnapshot prev = snapshot(T0, "2995.00");
        GoldPriceSnapshot latest = snapshot(T0.plusSeconds(60), "3000.00");
        history.add(prev);
        history.add(latest);

        GoldThresholdAlertEvaluator evaluator = new GoldThresholdAlertEvaluator(history, thresholdStore, scheduler);

        assertThat(evaluator.evaluate(latest)).isTrue();
        ArgumentCaptor<GoldThresholdAlertMessage> captor = ArgumentCaptor.forClass(GoldThresholdAlertMessage.class);
        verify(scheduler).schedule(captor.capture());
        assertThat(captor.getValue().direction()).isEqualTo(GoldThresholdDirection.UP);
        assertThat(captor.getValue().price()).isEqualByComparingTo("3000.00");
    }

    @Test
    void triggersDownSymmetricallyWhenCrossingFromAboveToExactThreshold() {
        GoldPriceHistory history = new GoldPriceHistory(new InMemoryGoldPriceSnapshotStore());
        GoldThresholdStore thresholdStore = mock(GoldThresholdStore.class);
        GoldThresholdAlertScheduler scheduler = mock(GoldThresholdAlertScheduler.class);
        when(thresholdStore.getThreshold()).thenReturn(Optional.of(new BigDecimal("3000.00")));
        when(thresholdStore.markTriggered(any(), any())).thenReturn(true);

        GoldPriceSnapshot prev = snapshot(T0, "3010.00");
        GoldPriceSnapshot latest = snapshot(T0.plusSeconds(60), "3000.00");
        history.add(prev);
        history.add(latest);

        GoldThresholdAlertEvaluator evaluator = new GoldThresholdAlertEvaluator(history, thresholdStore, scheduler);

        assertThat(evaluator.evaluate(latest)).isTrue();
        ArgumentCaptor<GoldThresholdAlertMessage> captor = ArgumentCaptor.forClass(GoldThresholdAlertMessage.class);
        verify(scheduler).schedule(captor.capture());
        assertThat(captor.getValue().direction()).isEqualTo(GoldThresholdDirection.DOWN);
    }

    @Test
    void doesNotTriggerWhenStayingOnSameSideOfThreshold() {
        GoldPriceHistory history = new GoldPriceHistory(new InMemoryGoldPriceSnapshotStore());
        GoldThresholdStore thresholdStore = mock(GoldThresholdStore.class);
        GoldThresholdAlertScheduler scheduler = mock(GoldThresholdAlertScheduler.class);
        when(thresholdStore.getThreshold()).thenReturn(Optional.of(new BigDecimal("3000.00")));

        history.add(snapshot(T0, "3010.00"));
        GoldPriceSnapshot latest = snapshot(T0.plusSeconds(60), "3005.00");
        history.add(latest);

        GoldThresholdAlertEvaluator evaluator = new GoldThresholdAlertEvaluator(history, thresholdStore, scheduler);

        assertThat(evaluator.evaluate(latest)).isFalse();
        verify(scheduler, never()).schedule(any());
    }

    private GoldPriceSnapshot snapshot(Instant time, String price) {
        return new GoldPriceSnapshot(time, new GoldApiResponse("gold", new BigDecimal(price), "XAU", time, time.toString()));
    }
}
