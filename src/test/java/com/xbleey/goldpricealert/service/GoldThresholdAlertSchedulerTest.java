package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.enums.GoldThresholdDirection;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.TaskScheduler;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GoldThresholdAlertSchedulerTest {

    private static final Instant NOW = Instant.parse("2026-05-01T10:00:00Z");

    @Test
    void scheduleTracksFuturesAndCancelPendingCancelsAll() {
        TaskScheduler taskScheduler = mock(TaskScheduler.class);
        GoldAlertEmailService emailService = mock(GoldAlertEmailService.class);
        List<ScheduledFuture<?>> futures = new ArrayList<>();
        when(taskScheduler.schedule(any(Runnable.class), any(Instant.class))).thenAnswer(inv -> {
            ScheduledFuture<?> future = mock(ScheduledFuture.class);
            when(future.isDone()).thenReturn(false);
            when(future.cancel(false)).thenReturn(true);
            futures.add(future);
            return future;
        });

        GoldThresholdAlertScheduler scheduler = new GoldThresholdAlertScheduler(
                taskScheduler,
                emailService,
                Clock.fixed(NOW, ZoneOffset.UTC)
        );

        GoldThresholdAlertMessage message = new GoldThresholdAlertMessage(
                new BigDecimal("3000"),
                new BigDecimal("3005"),
                GoldThresholdDirection.UP,
                NOW,
                List.of()
        );
        scheduler.schedule(message);

        assertThat(futures).hasSize(5);
        assertThat(scheduler.pendingCount()).isEqualTo(5);

        int cancelled = scheduler.cancelPending();

        assertThat(cancelled).isEqualTo(5);
        assertThat(scheduler.pendingCount()).isZero();
        for (ScheduledFuture<?> future : futures) {
            verify(future).cancel(false);
        }
    }
}
