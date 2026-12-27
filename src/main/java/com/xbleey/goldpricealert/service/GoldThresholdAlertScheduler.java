package com.xbleey.goldpricealert.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class GoldThresholdAlertScheduler {

    private static final Logger log = LoggerFactory.getLogger(GoldThresholdAlertScheduler.class);
    private static final List<Duration> SEND_DELAYS = List.of(
            Duration.ZERO,
            Duration.ofMinutes(1),
            Duration.ofMinutes(3),
            Duration.ofMinutes(6),
            Duration.ofMinutes(10)
    );

    private final TaskScheduler taskScheduler;
    private final GoldAlertEmailService emailService;
    private final Clock clock;
    private final Set<ScheduledFuture<?>> pendingFutures = ConcurrentHashMap.newKeySet();

    public GoldThresholdAlertScheduler(TaskScheduler taskScheduler, GoldAlertEmailService emailService, Clock clock) {
        this.taskScheduler = taskScheduler;
        this.emailService = emailService;
        this.clock = clock;
    }

    public void schedule(GoldThresholdAlertMessage message) {
        if (message == null) {
            return;
        }
        cancelPending();
        Instant base = Instant.now(clock);
        for (Duration delay : SEND_DELAYS) {
            Instant sendAt = base.plus(delay);
            AtomicReference<ScheduledFuture<?>> futureRef = new AtomicReference<>();
            ScheduledFuture<?> future = taskScheduler.schedule(() -> {
                try {
                    emailService.notifyThresholdAlert(message);
                } finally {
                    ScheduledFuture<?> self = futureRef.get();
                    if (self != null) {
                        pendingFutures.remove(self);
                    }
                }
            }, sendAt);
            if (future != null) {
                futureRef.set(future);
                if (!future.isDone()) {
                    pendingFutures.add(future);
                }
            }
        }
        if (log.isInfoEnabled()) {
            log.info("Scheduled {} threshold alert emails for {}", SEND_DELAYS.size(), message.alertTime());
        }
    }

    public int cancelPending() {
        int cancelled = 0;
        for (ScheduledFuture<?> future : List.copyOf(pendingFutures)) {
            pendingFutures.remove(future);
            if (!future.isDone() && future.cancel(false)) {
                cancelled++;
            }
        }
        if (cancelled > 0 && log.isInfoEnabled()) {
            log.info("Cancelled {} pending threshold alert reminder emails", cancelled);
        }
        return cancelled;
    }

    int pendingCount() {
        pendingFutures.removeIf(ScheduledFuture::isDone);
        return pendingFutures.size();
    }
}
