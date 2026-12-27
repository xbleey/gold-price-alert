package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.config.GoldProperties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GoldApiStatusMonitorTest {

    @Test
    void persistsFailureStateInRedisThrottlesNotificationsAndSendsResume() {
        GoldAlertEmailService emailService = mock(GoldAlertEmailService.class);
        GoldProperties properties = new GoldProperties();
        properties.setApiUrl(URI.create("https://api.gold-api.com/price/XAU/USD"));
        properties.setApiErrorNotifyInterval(Duration.ofMinutes(10));

        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-05-01T10:00:00Z"));
        Clock clock = new Clock() {
            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };

        Map<String, String> redis = new ConcurrentHashMap<>();
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenAnswer(inv -> redis.get(inv.getArgument(0, String.class)));
        doAnswer(inv -> {
            redis.put(inv.getArgument(0, String.class), inv.getArgument(1, String.class));
            return null;
        }).when(ops).set(anyString(), anyString(), any(Duration.class));
        when(redisTemplate.delete(any(Collection.class))).thenAnswer(inv -> {
            Collection<?> keys = inv.getArgument(0, Collection.class);
            keys.forEach(redis::remove);
            return (long) keys.size();
        });

        GoldApiStatusMonitor monitor = new GoldApiStatusMonitor(emailService, properties, clock, redisTemplate);

        // First failure notifies immediately with downtime = 0
        monitor.recordFailure("HTTP 500");
        // 5 minutes later: suppressed
        now.set(Instant.parse("2026-05-01T10:05:00Z"));
        monitor.recordFailure("HTTP 500");
        // 10 minutes later: notifies again with downtime = 10m
        now.set(Instant.parse("2026-05-01T10:10:00Z"));
        monitor.recordFailure("HTTP 503");

        ArgumentCaptor<GoldApiErrorMessage> errCaptor = ArgumentCaptor.forClass(GoldApiErrorMessage.class);
        verify(emailService, times(2)).notifyApiError(errCaptor.capture());
        assertThat(errCaptor.getAllValues().get(0).downtime()).isEqualTo(Duration.ZERO);
        assertThat(errCaptor.getAllValues().get(1).downtime()).isEqualTo(Duration.ofMinutes(10));
        assertThat(redis).isNotEmpty();

        // Simulate a fresh instance recovering using Redis state
        GoldApiStatusMonitor secondInstance = new GoldApiStatusMonitor(emailService, properties, clock, redisTemplate);
        now.set(Instant.parse("2026-05-01T10:15:00Z"));
        secondInstance.recordSuccess();

        ArgumentCaptor<GoldApiResumeMessage> resumeCaptor = ArgumentCaptor.forClass(GoldApiResumeMessage.class);
        verify(emailService, times(1)).notifyApiResume(resumeCaptor.capture());
        assertThat(resumeCaptor.getValue().downtime()).isEqualTo(Duration.ofMinutes(15));
        assertThat(redis).isEmpty();
    }
}
