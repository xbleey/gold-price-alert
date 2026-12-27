package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.model.GoldThresholdHistory;
import com.xbleey.goldpricealert.repository.GoldThresholdHistoryStore;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class GoldThresholdStoreTest {

    private static final Instant NOW = Instant.parse("2024-01-01T00:00:00Z");

    @Test
    void getThresholdReturnsEmptyWhenNoPendingRecord() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        GoldThresholdHistoryStore historyStore = mock(GoldThresholdHistoryStore.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        when(historyStore.findLatestPending()).thenReturn(Optional.empty());
        when(redisTemplate.opsForValue()).thenReturn(ops);
        when(ops.get("gold:alert:threshold")).thenReturn(null);

        GoldThresholdStore store = new GoldThresholdStore(redisTemplate, historyStore, clock);

        assertThat(store.getThreshold()).isEmpty();
        verify(historyStore).findLatestPending();
    }

    @Test
    void setThresholdCreatesNewWithTtlAndCancelsPendingReminders() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        GoldThresholdHistoryStore historyStore = mock(GoldThresholdHistoryStore.class);
        GoldThresholdAlertScheduler scheduler = mock(GoldThresholdAlertScheduler.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        when(historyStore.findLatest()).thenReturn(Optional.empty());
        when(redisTemplate.opsForValue()).thenReturn(ops);

        GoldThresholdStore store = new GoldThresholdStore(redisTemplate, historyStore, clock, scheduler);

        store.setThreshold(new BigDecimal("4500"));

        ArgumentCaptor<GoldThresholdHistory> captor = ArgumentCaptor.forClass(GoldThresholdHistory.class);
        verify(historyStore).clearAllPending();
        verify(historyStore).save(captor.capture());
        GoldThresholdHistory saved = captor.getValue();
        assertThat(saved.getThreshold()).isEqualByComparingTo("4500");
        assertThat(saved.getSetAt()).isEqualTo(NOW);
        assertThat(saved.getStatus()).isEqualTo(GoldThresholdHistory.STATUS_PENDING);
        verify(ops).set(eq("gold:alert:threshold"), eq("4500"), any(Duration.class));
        verify(scheduler).cancelPending();
    }

    @Test
    void setThresholdEvictsStaleCacheWhenRedisWriteFails() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        GoldThresholdHistoryStore historyStore = mock(GoldThresholdHistoryStore.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        when(historyStore.findLatest()).thenReturn(Optional.empty());
        when(redisTemplate.opsForValue()).thenReturn(ops);
        doThrow(new RuntimeException("redis write failed"))
                .when(ops).set(eq("gold:alert:threshold"), eq("4500"), any(Duration.class));

        GoldThresholdStore store = new GoldThresholdStore(redisTemplate, historyStore, clock);

        store.setThreshold(new BigDecimal("4500"));

        verify(redisTemplate).delete("gold:alert:threshold");
    }

    @Test
    void setThresholdUpdatesPendingRecord() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        GoldThresholdHistoryStore historyStore = mock(GoldThresholdHistoryStore.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        GoldThresholdHistory existing = new GoldThresholdHistory();
        existing.setId(1L);
        existing.setStatus(GoldThresholdHistory.STATUS_PENDING);
        when(historyStore.findLatest()).thenReturn(Optional.of(existing));
        when(redisTemplate.opsForValue()).thenReturn(ops);

        GoldThresholdStore store = new GoldThresholdStore(redisTemplate, historyStore, clock);

        store.setThreshold(new BigDecimal("4600"));

        ArgumentCaptor<GoldThresholdHistory> captor = ArgumentCaptor.forClass(GoldThresholdHistory.class);
        verify(historyStore).update(captor.capture());
        GoldThresholdHistory updated = captor.getValue();
        assertThat(updated.getId()).isEqualTo(1L);
        assertThat(updated.getThreshold()).isEqualByComparingTo("4600");
        assertThat(updated.getSetAt()).isEqualTo(NOW);
        assertThat(updated.getStatus()).isEqualTo(GoldThresholdHistory.STATUS_PENDING);
        verify(ops).set(eq("gold:alert:threshold"), eq("4600"), any(Duration.class));
    }

    @Test
    void setThresholdCreatesNewWhenLatestTriggered() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        GoldThresholdHistoryStore historyStore = mock(GoldThresholdHistoryStore.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        GoldThresholdHistory existing = new GoldThresholdHistory();
        existing.setId(1L);
        existing.setStatus(GoldThresholdHistory.STATUS_TRIGGERED);
        when(historyStore.findLatest()).thenReturn(Optional.of(existing));
        when(redisTemplate.opsForValue()).thenReturn(ops);

        GoldThresholdStore store = new GoldThresholdStore(redisTemplate, historyStore, clock);

        store.setThreshold(new BigDecimal("4700"));

        ArgumentCaptor<GoldThresholdHistory> captor = ArgumentCaptor.forClass(GoldThresholdHistory.class);
        verify(historyStore).save(captor.capture());
        GoldThresholdHistory saved = captor.getValue();
        assertThat(saved.getId()).isNull();
        assertThat(saved.getThreshold()).isEqualByComparingTo("4700");
        assertThat(saved.getStatus()).isEqualTo(GoldThresholdHistory.STATUS_PENDING);
        verify(ops).set(eq("gold:alert:threshold"), eq("4700"), any(Duration.class));
    }

    @Test
    void setThresholdRejectsZeroAndNegativeValues() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        GoldThresholdHistoryStore historyStore = mock(GoldThresholdHistoryStore.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        GoldThresholdStore store = new GoldThresholdStore(redisTemplate, historyStore, clock);

        assertThatThrownBy(() -> store.setThreshold(BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("> 0");

        assertThatThrownBy(() -> store.setThreshold(new BigDecimal("-1")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("> 0");
    }

    @Test
    void markTriggeredReturnsFalseWhenNoPending() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        GoldThresholdHistoryStore historyStore = mock(GoldThresholdHistoryStore.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        when(historyStore.findLatestPending()).thenReturn(Optional.empty());

        GoldThresholdStore store = new GoldThresholdStore(redisTemplate, historyStore, clock);

        assertThat(store.markTriggered(NOW, new BigDecimal("4800"))).isFalse();
        verify(historyStore).findLatestPending();
        verifyNoMoreInteractions(historyStore);
        verifyNoInteractions(redisTemplate);
    }

    @Test
    void markTriggeredClearsCacheWhenUpdated() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        GoldThresholdHistoryStore historyStore = mock(GoldThresholdHistoryStore.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        GoldThresholdHistory active = new GoldThresholdHistory();
        active.setId(5L);
        active.setStatus(GoldThresholdHistory.STATUS_PENDING);
        when(historyStore.findLatestPending()).thenReturn(Optional.of(active));
        when(historyStore.markTriggered(5L, NOW, new BigDecimal("4800"))).thenReturn(true);

        GoldThresholdStore store = new GoldThresholdStore(redisTemplate, historyStore, clock);

        assertThat(store.markTriggered(NOW, new BigDecimal("4800"))).isTrue();
        verify(redisTemplate).delete("gold:alert:threshold");
    }

    @Test
    void clearThresholdClearsAllPendingAndCancelsReminders() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        GoldThresholdHistoryStore historyStore = mock(GoldThresholdHistoryStore.class);
        GoldThresholdAlertScheduler scheduler = mock(GoldThresholdAlertScheduler.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

        GoldThresholdStore store = new GoldThresholdStore(redisTemplate, historyStore, clock, scheduler);

        store.clearThreshold();

        verify(historyStore).clearAllPending();
        verify(redisTemplate).delete("gold:alert:threshold");
        verify(scheduler).cancelPending();
    }
}
