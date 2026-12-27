package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.config.GoldProperties;
import com.xbleey.goldpricealert.model.GoldApiResponse;
import com.xbleey.goldpricealert.model.GoldPriceSnapshot;
import com.xbleey.goldpricealert.repository.GoldAlertHistoryStore;
import com.xbleey.goldpricealert.support.InMemoryGoldPriceSnapshotStore;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GoldPriceFetcherTest {

    private MockWebServer server;

    @BeforeEach
    void setUp() throws IOException {
        server = new MockWebServer();
        server.start();
    }

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
    }

    @Test
    void fetchesDuringTradingDay() {
        Clock clock = Clock.fixed(Instant.parse("2026-01-05T12:00:00Z"), ZoneOffset.UTC);
        FetcherFixture fixture = newFetcher(clock);

        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setBody("""
                        {"name":"gold","price":1934.56,"symbol":"XAU","updatedAt":"2026-01-05T11:59:00Z","updatedAtReadable":"2026-01-05 11:59:00"}
                        """));

        fixture.fetcher.fetch();

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(fixture.history.getAll()).hasSize(1);
        verify(fixture.apiStatusMonitor).recordSuccess();
    }

    @Test
    void fetchesOnSundayEveningOpenAndEasterMondayAndBoxingDay() {
        // Sunday 22:30 UTC (XAU/USD market open)
        FetcherFixture sundayOpen = newFetcher(Clock.fixed(Instant.parse("2026-01-04T22:30:00Z"), ZoneOffset.UTC));
        server.enqueue(validResponse("1934.56"));
        sundayOpen.fetcher.fetch();
        assertThat(sundayOpen.history.getAll()).hasSize(1);

        // Easter Monday 2026-04-06 (US/Asia active)
        FetcherFixture easterMonday = newFetcher(Clock.fixed(Instant.parse("2026-04-06T12:00:00Z"), ZoneOffset.UTC));
        server.enqueue(validResponse("1935.00"));
        easterMonday.fetcher.fetch();
        assertThat(easterMonday.history.getAll()).hasSize(1);

        // Boxing Day 2025-12-26 (Friday, US/COMEX open)
        FetcherFixture boxingDay = newFetcher(Clock.fixed(Instant.parse("2025-12-26T12:00:00Z"), ZoneOffset.UTC));
        server.enqueue(validResponse("1936.00"));
        boxingDay.fetcher.fetch();
        assertThat(boxingDay.history.getAll()).hasSize(1);
    }

    @Test
    void skipsOnFridayLateNightWeekendAndGlobalHolidays() {
        // Friday 22:30 UTC (market closed)
        FetcherFixture fridayClosed = newFetcher(Clock.fixed(Instant.parse("2026-01-02T22:30:00Z"), ZoneOffset.UTC));
        fridayClosed.fetcher.fetch();
        assertThat(server.getRequestCount()).isZero();

        // Sunday midday UTC
        FetcherFixture sundayClosed = newFetcher(Clock.fixed(Instant.parse("2026-01-04T12:00:00Z"), ZoneOffset.UTC));
        sundayClosed.fetcher.fetch();
        assertThat(server.getRequestCount()).isZero();

        // Good Friday 2026-04-03
        FetcherFixture goodFriday = newFetcher(Clock.fixed(Instant.parse("2026-04-03T12:00:00Z"), ZoneOffset.UTC));
        goodFriday.fetcher.fetch();
        assertThat(server.getRequestCount()).isZero();

        // Christmas Day 2026-12-25
        FetcherFixture christmas = newFetcher(Clock.fixed(Instant.parse("2026-12-25T12:00:00Z"), ZoneOffset.UTC));
        christmas.fetcher.fetch();
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void rejectsNullOrNonPositivePriceAndHandlesMissingUpdatedAt() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-01-05T12:00:00Z"), ZoneOffset.UTC);
        FetcherFixture fixture = newFetcher(clock);

        server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"name\":\"gold\",\"price\":null,\"symbol\":\"XAU\"}"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"name\":\"gold\",\"price\":0,\"symbol\":\"XAU\"}"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"name\":\"gold\",\"price\":-10,\"symbol\":\"XAU\"}"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"name\":\"gold\",\"price\":2950.50,\"symbol\":\"XAU\"}"));

        assertThat(fixture.fetcher.fetchOnce()).isPresent();
        assertThat(server.getRequestCount()).isEqualTo(4);
        assertThat(fixture.history.getAll()).hasSize(1);
        assertThat(fixture.history.getAll().getFirst().price()).isEqualByComparingTo("2950.50");
        verify(fixture.retrySleeper, times(3)).pause(Duration.ofSeconds(5));
    }

    @Test
    void skipsPersistingWhenPriceMatchesLatestSnapshot() {
        Clock clock = Clock.fixed(Instant.parse("2026-01-05T12:00:00Z"), ZoneOffset.UTC);
        FetcherFixture fixture = newFetcher(clock);

        server.enqueue(validResponse("1934.56"));
        server.enqueue(validResponse("1934.560"));

        fixture.fetcher.fetchOnce();
        fixture.fetcher.fetchOnce();

        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(fixture.history.getAll()).hasSize(1);
    }

    @Test
    void retriesThreeTimesBeforeReportingFailure() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-01-05T12:00:00Z"), ZoneOffset.UTC);
        FetcherFixture fixture = newFetcher(clock);

        server.enqueue(new MockResponse().setResponseCode(500));
        server.enqueue(new MockResponse().setResponseCode(500));
        server.enqueue(new MockResponse().setResponseCode(500));
        server.enqueue(new MockResponse().setResponseCode(500));

        assertThat(fixture.fetcher.fetchOnce()).isEmpty();

        assertThat(server.getRequestCount()).isEqualTo(4);
        verify(fixture.retrySleeper, times(3)).pause(Duration.ofSeconds(5));
        verify(fixture.apiStatusMonitor).recordFailure("HTTP status 500");
        verify(fixture.apiStatusMonitor, never()).recordSuccess();
    }

    @Test
    void succeedsOnFourthAttemptWithoutReportingFailure() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-01-05T12:00:00Z"), ZoneOffset.UTC);
        FetcherFixture fixture = newFetcher(clock);

        server.enqueue(new MockResponse().setResponseCode(500));
        server.enqueue(new MockResponse().setResponseCode(500));
        server.enqueue(new MockResponse().setResponseCode(500));
        server.enqueue(validResponse("1934.56"));

        assertThat(fixture.fetcher.fetchOnce()).isPresent();

        assertThat(server.getRequestCount()).isEqualTo(4);
        assertThat(fixture.history.getAll()).hasSize(1);
        verify(fixture.retrySleeper, times(3)).pause(Duration.ofSeconds(5));
        verify(fixture.apiStatusMonitor).recordSuccess();
        verify(fixture.apiStatusMonitor, never()).recordFailure("HTTP status 500");
    }

    @Test
    void cleanupExpiredSnapshotsDeletesOnlyOldRecords() {
        Instant now = Instant.parse("2026-05-01T03:00:00Z");
        FetcherFixture fixture = newFetcher(Clock.fixed(now, ZoneOffset.UTC));
        fixture.history.add(new GoldPriceSnapshot(
                now.minus(Duration.ofDays(100)),
                new GoldApiResponse("gold", new BigDecimal("2800"), "XAU", now.minus(Duration.ofDays(100)), "old")
        ));
        fixture.history.add(new GoldPriceSnapshot(
                now.minus(Duration.ofDays(10)),
                new GoldApiResponse("gold", new BigDecimal("3000"), "XAU", now.minus(Duration.ofDays(10)), "recent")
        ));

        fixture.fetcher.cleanupExpiredSnapshots();

        assertThat(fixture.history.getAll()).hasSize(1);
        assertThat(fixture.history.getAll().getFirst().price()).isEqualByComparingTo("3000");
    }

    private MockResponse validResponse(String price) {
        return new MockResponse()
                .setResponseCode(200)
                .setBody("""
                        {"name":"gold","price":%s,"symbol":"XAU","updatedAt":"2026-01-05T11:59:00Z","updatedAtReadable":"2026-01-05 11:59:00"}
                        """.formatted(price));
    }

    private FetcherFixture newFetcher(Clock clock) {
        GoldProperties properties = new GoldProperties();
        properties.setApiUrl(server.url("/").uri());
        properties.setFetchInterval(Duration.ofSeconds(5));
        properties.setSnapshotRetentionDays(90);

        GoldPriceHistory history = new GoldPriceHistory(new InMemoryGoldPriceSnapshotStore());
        GoldApiStatusMonitor apiStatusMonitor = mock(GoldApiStatusMonitor.class);
        FetchRetrySleeper retrySleeper = mock(FetchRetrySleeper.class);
        GoldAlertEvaluator evaluator = new GoldAlertEvaluator(
                history,
                clock,
                GoldAlertNotifier.noop(),
                configStore(),
                GoldAlertHistoryStore.noop()
        );
        ObjectMapper objectMapper = JsonMapper.builder().build();

        GoldPriceFetcher fetcher = new GoldPriceFetcher(
                new OkHttpClient(),
                objectMapper,
                properties,
                history,
                evaluator,
                null,
                apiStatusMonitor,
                retrySleeper,
                clock
        );
        return new FetcherFixture(fetcher, history, apiStatusMonitor, retrySleeper);
    }

    private record FetcherFixture(
            GoldPriceFetcher fetcher,
            GoldPriceHistory history,
            GoldApiStatusMonitor apiStatusMonitor,
            FetchRetrySleeper retrySleeper
    ) {
    }

    private static GoldAlertLevelConfigStore configStore() {
        GoldAlertLevelConfigStore store = mock(GoldAlertLevelConfigStore.class);
        when(store.listLevels()).thenReturn(List.of(
                new GoldAlertLevelConfig("P1", 1, BigDecimal.valueOf(0.10), 1, 30, true),
                new GoldAlertLevelConfig("P2", 2, BigDecimal.valueOf(0.30), 5, 15, true),
                new GoldAlertLevelConfig("P3", 3, BigDecimal.valueOf(0.60), 15, 10, true),
                new GoldAlertLevelConfig("P4", 4, BigDecimal.ONE, 60, 5, true),
                new GoldAlertLevelConfig("P5", 5, BigDecimal.valueOf(2.00), 60, 0, true)
        ));
        return store;
    }
}
