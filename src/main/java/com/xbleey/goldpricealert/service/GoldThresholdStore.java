package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.model.GoldThresholdHistory;
import com.xbleey.goldpricealert.repository.GoldThresholdHistoryStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

@Service
public class GoldThresholdStore {

    private static final Logger log = LoggerFactory.getLogger(GoldThresholdStore.class);
    private static final String THRESHOLD_KEY = "gold:alert:threshold";
    private static final Duration CACHE_TTL = Duration.ofMinutes(10);

    private final StringRedisTemplate redisTemplate;
    private final GoldThresholdHistoryStore historyStore;
    private final Clock clock;
    private final GoldThresholdAlertScheduler scheduler;
    private final Object writeLock = new Object();

    @Autowired
    public GoldThresholdStore(
            StringRedisTemplate redisTemplate,
            GoldThresholdHistoryStore historyStore,
            Clock clock,
            GoldThresholdAlertScheduler scheduler
    ) {
        this.redisTemplate = redisTemplate;
        this.historyStore = historyStore;
        this.clock = clock;
        this.scheduler = scheduler;
    }

    public GoldThresholdStore(StringRedisTemplate redisTemplate, GoldThresholdHistoryStore historyStore, Clock clock) {
        this(redisTemplate, historyStore, clock, null);
    }

    public Optional<BigDecimal> getThreshold() {
        Optional<BigDecimal> cached = readThresholdFromCache();
        if (cached.isPresent()) {
            return cached;
        }
        Optional<GoldThresholdHistory> record = historyStore.findLatestPending();
        record.ifPresent(history -> cacheThreshold(history.getThreshold()));
        return record.map(GoldThresholdHistory::getThreshold);
    }

    @Transactional
    public BigDecimal setThreshold(BigDecimal threshold) {
        if (threshold == null) {
            throw new IllegalArgumentException("threshold must not be null");
        }
        if (threshold.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("threshold must be > 0");
        }
        synchronized (writeLock) {
            Instant now = clock.instant();
            Optional<GoldThresholdHistory> latest = historyStore.findLatest();
            GoldThresholdHistory record = latest.filter(GoldThresholdHistory::isPending)
                    .orElseGet(GoldThresholdHistory::new);
            record.setThreshold(threshold);
            record.setSetAt(now);
            record.setStatus(GoldThresholdHistory.STATUS_PENDING);
            record.setTriggeredAt(null);
            record.setTriggeredPrice(null);
            if (record.getId() == null) {
                historyStore.clearAllPending();
                historyStore.save(record);
            } else {
                historyStore.update(record);
            }
            if (!cacheThreshold(threshold)) {
                clearCache();
            }
            if (scheduler != null) {
                scheduler.cancelPending();
            }
            return threshold;
        }
    }

    public boolean markTriggered(Instant triggeredAt, BigDecimal triggeredPrice) {
        synchronized (writeLock) {
            Optional<GoldThresholdHistory> active = historyStore.findLatestPending();
            if (active.isEmpty()) {
                return false;
            }
            boolean updated = historyStore.markTriggered(active.get().getId(), triggeredAt, triggeredPrice);
            if (updated) {
                clearCache();
            }
            return updated;
        }
    }

    public void clearThreshold() {
        synchronized (writeLock) {
            historyStore.clearAllPending();
            clearCache();
            if (scheduler != null) {
                scheduler.cancelPending();
            }
        }
    }

    private boolean cacheThreshold(BigDecimal threshold) {
        if (threshold == null || redisTemplate == null) {
            return false;
        }
        try {
            redisTemplate.opsForValue().set(THRESHOLD_KEY, threshold.toPlainString(), CACHE_TTL);
            return true;
        } catch (Exception ex) {
            log.warn("Failed to cache threshold to redis", ex);
            return false;
        }
    }

    private Optional<BigDecimal> readThresholdFromCache() {
        if (redisTemplate == null) {
            return Optional.empty();
        }
        try {
            String cached = redisTemplate.opsForValue().get(THRESHOLD_KEY);
            if (cached == null || cached.isBlank()) {
                return Optional.empty();
            }
            BigDecimal value = new BigDecimal(cached.trim());
            if (value.compareTo(BigDecimal.ZERO) <= 0) {
                clearCache();
                return Optional.empty();
            }
            return Optional.of(value);
        } catch (Exception ex) {
            log.warn("Failed to read threshold from redis", ex);
            return Optional.empty();
        }
    }

    private void clearCache() {
        if (redisTemplate == null) {
            return;
        }
        try {
            redisTemplate.delete(THRESHOLD_KEY);
        } catch (Exception ex) {
            log.warn("Failed to clear threshold from redis", ex);
        }
    }
}
