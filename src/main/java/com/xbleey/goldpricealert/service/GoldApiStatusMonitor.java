package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.config.GoldProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

@Service
public class GoldApiStatusMonitor {

    private static final Logger log = LoggerFactory.getLogger(GoldApiStatusMonitor.class);
    private static final Duration DEFAULT_ERROR_NOTIFY_INTERVAL = Duration.ofMinutes(10);
    private static final Duration STATE_TTL = Duration.ofHours(24);
    private static final String FIRST_FAILURE_KEY = "gold:api:status:firstFailureAt";
    private static final String LAST_NOTIFICATION_KEY = "gold:api:status:lastNotificationAt";

    private final GoldAlertEmailService emailService;
    private final GoldProperties properties;
    private final Clock clock;
    private final StringRedisTemplate redisTemplate;
    private final Object lock = new Object();
    private Instant firstFailureAt;
    private Instant lastNotificationAt;

    @Autowired
    public GoldApiStatusMonitor(
            GoldAlertEmailService emailService,
            GoldProperties properties,
            Clock clock,
            StringRedisTemplate redisTemplate
    ) {
        this.emailService = emailService;
        this.properties = properties;
        this.clock = clock;
        this.redisTemplate = redisTemplate;
    }

    public GoldApiStatusMonitor(GoldAlertEmailService emailService, GoldProperties properties, Clock clock) {
        this(emailService, properties, clock, null);
    }

    public void recordFailure(String errorDetail) {
        Instant now = Instant.now(clock);
        GoldApiErrorMessage message = null;
        synchronized (lock) {
            Instant currentFirstFailure = resolveFirstFailureAt();
            Instant currentLastNotification = resolveLastNotificationAt();
            if (currentFirstFailure == null) {
                currentFirstFailure = now;
                persistFirstFailureAt(now);
            }
            if (shouldNotify(currentLastNotification, now)) {
                Duration downtime = Duration.between(currentFirstFailure, now);
                if (downtime.isNegative()) {
                    downtime = Duration.ZERO;
                }
                message = new GoldApiErrorMessage(
                        now,
                        properties.getApiUrl() == null ? null : properties.getApiUrl().toString(),
                        errorDetail,
                        downtime
                );
                persistLastNotificationAt(now);
            }
        }
        if (message != null) {
            emailService.notifyApiError(message);
        }
    }

    public void recordSuccess() {
        GoldApiResumeMessage message = null;
        Instant now = Instant.now(clock);
        synchronized (lock) {
            Instant currentFirstFailure = resolveFirstFailureAt();
            if (currentFirstFailure == null) {
                return;
            }
            Duration downtime = Duration.between(currentFirstFailure, now);
            if (downtime.isNegative()) {
                downtime = Duration.ZERO;
            }
            message = new GoldApiResumeMessage(
                    now,
                    currentFirstFailure,
                    downtime,
                    properties.getApiUrl() == null ? null : properties.getApiUrl().toString()
            );
            clearState();
        }
        if (message != null) {
            emailService.notifyApiResume(message);
        }
    }

    private boolean shouldNotify(Instant currentLastNotification, Instant now) {
        if (currentLastNotification == null) {
            return true;
        }
        Duration elapsed = Duration.between(currentLastNotification, now);
        return elapsed.compareTo(errorNotifyInterval()) >= 0;
    }

    private Duration errorNotifyInterval() {
        if (properties == null || properties.getApiErrorNotifyInterval() == null
                || properties.getApiErrorNotifyInterval().isZero()
                || properties.getApiErrorNotifyInterval().isNegative()) {
            return DEFAULT_ERROR_NOTIFY_INTERVAL;
        }
        return properties.getApiErrorNotifyInterval();
    }

    private Instant resolveFirstFailureAt() {
        Instant cached = readInstant(FIRST_FAILURE_KEY);
        if (cached != null) {
            firstFailureAt = cached;
            return cached;
        }
        return firstFailureAt;
    }

    private Instant resolveLastNotificationAt() {
        Instant cached = readInstant(LAST_NOTIFICATION_KEY);
        if (cached != null) {
            lastNotificationAt = cached;
            return cached;
        }
        return lastNotificationAt;
    }

    private void persistFirstFailureAt(Instant value) {
        firstFailureAt = value;
        writeInstant(FIRST_FAILURE_KEY, value);
    }

    private void persistLastNotificationAt(Instant value) {
        lastNotificationAt = value;
        writeInstant(LAST_NOTIFICATION_KEY, value);
    }

    private void clearState() {
        firstFailureAt = null;
        lastNotificationAt = null;
        if (redisTemplate == null) {
            return;
        }
        try {
            redisTemplate.delete(List.of(FIRST_FAILURE_KEY, LAST_NOTIFICATION_KEY));
        } catch (Exception ex) {
            log.warn("Failed to clear API status state in redis", ex);
        }
    }

    private Instant readInstant(String key) {
        if (redisTemplate == null) {
            return null;
        }
        try {
            ValueOperations<String, String> ops = redisTemplate.opsForValue();
            if (ops == null) {
                return null;
            }
            String value = ops.get(key);
            if (value == null || value.isBlank()) {
                return null;
            }
            return Instant.ofEpochMilli(Long.parseLong(value.trim()));
        } catch (Exception ex) {
            log.warn("Failed to read API status state from redis: key={}", key, ex);
            return null;
        }
    }

    private void writeInstant(String key, Instant value) {
        if (redisTemplate == null || value == null) {
            return;
        }
        try {
            ValueOperations<String, String> ops = redisTemplate.opsForValue();
            if (ops != null) {
                ops.set(key, String.valueOf(value.toEpochMilli()), STATE_TTL);
            }
        } catch (Exception ex) {
            log.warn("Failed to persist API status state to redis: key={}", key, ex);
        }
    }
}
