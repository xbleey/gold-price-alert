package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.enums.GoldThresholdDirection;
import com.xbleey.goldpricealert.model.GoldPriceSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Service
public class GoldThresholdAlertEvaluator {

    private static final Logger log = LoggerFactory.getLogger(GoldThresholdAlertEvaluator.class);

    private final GoldPriceHistory history;
    private final GoldThresholdStore thresholdStore;
    private final GoldThresholdAlertScheduler scheduler;

    public GoldThresholdAlertEvaluator(
            GoldPriceHistory history,
            GoldThresholdStore thresholdStore,
            GoldThresholdAlertScheduler scheduler
    ) {
        this.history = history;
        this.thresholdStore = thresholdStore;
        this.scheduler = scheduler;
    }

    public boolean evaluate(GoldPriceSnapshot latest) {
        if (latest == null || latest.price() == null || latest.price().compareTo(BigDecimal.ZERO) <= 0) {
            return false;
        }
        Optional<BigDecimal> thresholdOpt = thresholdStore.getThreshold();
        if (thresholdOpt.isEmpty()) {
            return false;
        }
        BigDecimal threshold = thresholdOpt.get();
        if (threshold.compareTo(BigDecimal.ZERO) <= 0) {
            return false;
        }
        GoldPriceSnapshot previous = findPreviousSnapshot(latest);
        if (previous == null) {
            return false;
        }
        GoldThresholdDirection direction = resolveDirection(previous, latest, threshold);
        if (direction == null) {
            return false;
        }
        GoldThresholdAlertMessage message = new GoldThresholdAlertMessage(
                threshold,
                latest.price(),
                direction,
                latest.fetchedAt(),
                history.getRecent(60)
        );
        boolean triggered = thresholdStore.markTriggered(latest.fetchedAt(), latest.price());
        if (!triggered) {
            return false;
        }
        scheduler.schedule(message);
        if (log.isWarnEnabled()) {
            log.warn("Threshold alert triggered: {} {}", direction, threshold.toPlainString());
        }
        return true;
    }

    private GoldPriceSnapshot findPreviousSnapshot(GoldPriceSnapshot latest) {
        List<GoldPriceSnapshot> recent = history.getRecent(5);
        for (GoldPriceSnapshot candidate : recent) {
            if (candidate == null || candidate.price() == null) {
                continue;
            }
            if (candidate == latest) {
                continue;
            }
            if (latest.getId() != null && Objects.equals(latest.getId(), candidate.getId())) {
                continue;
            }
            if (latest.fetchedAt() != null && candidate.fetchedAt() != null
                    && candidate.fetchedAt().isAfter(latest.fetchedAt())) {
                continue;
            }
            if (latest.getId() == null && latest.fetchedAt() != null
                    && Objects.equals(latest.fetchedAt(), candidate.fetchedAt())
                    && latest.price().compareTo(candidate.price()) == 0) {
                continue;
            }
            return candidate;
        }
        return null;
    }

    private GoldThresholdDirection resolveDirection(
            GoldPriceSnapshot previous,
            GoldPriceSnapshot latest,
            BigDecimal threshold
    ) {
        if (previous == null || latest == null || threshold == null
                || previous.price() == null || latest.price() == null) {
            return null;
        }
        int prevCmp = previous.price().compareTo(threshold);
        int latestCmp = latest.price().compareTo(threshold);
        if (prevCmp > 0 && latestCmp <= 0) {
            return GoldThresholdDirection.DOWN;
        }
        if (prevCmp < 0 && latestCmp >= 0) {
            return GoldThresholdDirection.UP;
        }
        return null;
    }
}
