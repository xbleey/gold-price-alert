package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.config.GoldProperties;
import com.xbleey.goldpricealert.model.GoldApiResponse;
import com.xbleey.goldpricealert.model.GoldPriceSnapshot;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.Month;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class GoldPriceFetcher {

    private static final Logger log = LoggerFactory.getLogger(GoldPriceFetcher.class);
    private static final int MAX_FETCH_ATTEMPTS = 4;
    private static final Duration RETRY_DELAY = Duration.ofSeconds(5);
    private static final LocalTime MARKET_WEEKEND_BOUNDARY_UTC = LocalTime.of(22, 0);
    private static final DateTimeFormatter LOG_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final OkHttpClient okHttpClient;
    private final ObjectMapper objectMapper;
    private final GoldProperties properties;
    private final GoldPriceHistory history;
    private final GoldAlertEvaluator evaluator;
    private final GoldThresholdAlertEvaluator thresholdEvaluator;
    private final GoldApiStatusMonitor apiStatusMonitor;
    private final FetchRetrySleeper retrySleeper;
    private final Clock clock;
    private final ReentrantLock fetchLock = new ReentrantLock();

    public GoldPriceFetcher(
            OkHttpClient okHttpClient,
            ObjectMapper objectMapper,
            GoldProperties properties,
            GoldPriceHistory history,
            GoldAlertEvaluator evaluator,
            GoldThresholdAlertEvaluator thresholdEvaluator,
            GoldApiStatusMonitor apiStatusMonitor,
            FetchRetrySleeper retrySleeper,
            Clock clock
    ) {
        this.okHttpClient = okHttpClient;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.history = history;
        this.evaluator = evaluator;
        this.thresholdEvaluator = thresholdEvaluator;
        this.apiStatusMonitor = apiStatusMonitor;
        this.retrySleeper = retrySleeper;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "#{@goldProperties.fetchInterval.toMillis()}")
    public void fetch() {
        if (!shouldFetchNow()) {
            return;
        }
        if (!fetchLock.tryLock()) {
            log.debug("Skip scheduled fetch: another fetch is already in progress");
            return;
        }
        try {
            fetchOnceInternal();
        } finally {
            fetchLock.unlock();
        }
    }

    @Scheduled(cron = "0 0 3 * * *", zone = "UTC")
    public void cleanupExpiredSnapshots() {
        int retentionDays = properties.getSnapshotRetentionDays();
        if (retentionDays <= 0) {
            return;
        }
        Instant cutoff = Instant.now(clock).minus(Duration.ofDays(retentionDays));
        try {
            int deleted = history.cleanupOlderThan(cutoff);
            if (deleted > 0) {
                log.info("Cleaned up {} expired gold price snapshots older than {}", deleted, cutoff);
            }
        } catch (Exception ex) {
            log.warn("Failed to clean up expired gold price snapshots", ex);
        }
    }

    public Optional<GoldPriceSnapshot> fetchOnce() {
        fetchLock.lock();
        try {
            return fetchOnceInternal();
        } finally {
            fetchLock.unlock();
        }
    }

    private Optional<GoldPriceSnapshot> fetchOnceInternal() {
        Request request = new Request.Builder()
                .url(properties.getApiUrl().toString())
                .get()
                .build();
        String lastFailureDetail = null;
        for (int attempt = 1; attempt <= MAX_FETCH_ATTEMPTS; attempt++) {
            FetchAttemptResult result = executeFetch(request);
            if (result.snapshot() != null) {
                GoldPriceSnapshot snapshot = result.snapshot();
                apiStatusMonitor.recordSuccess();
                boolean stored = history.addIfPriceChanged(snapshot);
                if (!stored) {
                    log.info("Fetched gold price unchanged: {} time:{}, skip persisting", snapshot.price(), result.updatedAtFormatted());
                    return Optional.of(snapshot);
                }
                boolean alerted = evaluator.evaluate(snapshot);
                if (thresholdEvaluator != null) {
                    thresholdEvaluator.evaluate(snapshot);
                }
                if (!alerted) {
                    log.info("Fetched gold price: {} time:{}", snapshot.price(), result.updatedAtFormatted());
                }
                return Optional.of(snapshot);
            }
            lastFailureDetail = result.failureDetail();
            if (attempt == MAX_FETCH_ATTEMPTS) {
                break;
            }
            log.warn(
                    "Failed to fetch gold price on attempt {}/{}, retrying in {}s: {}",
                    attempt,
                    MAX_FETCH_ATTEMPTS,
                    RETRY_DELAY.toSeconds(),
                    lastFailureDetail
            );
            if (!pauseBeforeRetry(attempt)) {
                apiStatusMonitor.recordFailure("Retry interrupted");
                return Optional.empty();
            }
        }
        apiStatusMonitor.recordFailure(lastFailureDetail);
        return Optional.empty();
    }

    private boolean shouldFetchNow() {
        ZonedDateTime utcNow = Instant.now(clock).atZone(ZoneOffset.UTC);
        if (!isMarketOpenUtc(utcNow)) {
            log.debug("Skip fetch: outside XAU/USD trading window (UTC), time={}", utcNow);
            return false;
        }
        return true;
    }

    private FetchAttemptResult executeFetch(Request request) {
        try (Response httpResponse = okHttpClient.newCall(request).execute()) {
            if (!httpResponse.isSuccessful()) {
                String errorDetail = "HTTP status " + httpResponse.code();
                log.warn("Gold API returned http status {}", httpResponse.code());
                return FetchAttemptResult.failure(errorDetail);
            }
            if (httpResponse.body() == null) {
                log.warn("Gold API returned empty body");
                return FetchAttemptResult.failure("Empty response body");
            }
            GoldApiResponse response = objectMapper.readValue(
                    httpResponse.body().byteStream(),
                    GoldApiResponse.class
            );
            if (response == null || response.price() == null || response.price().compareTo(BigDecimal.ZERO) <= 0) {
                String detail = "Invalid price in Gold API response: " + (response == null ? "null" : response.price());
                log.warn(detail);
                return FetchAttemptResult.failure(detail);
            }
            Instant fetchedAt = Instant.now(clock);
            GoldPriceSnapshot snapshot = new GoldPriceSnapshot(fetchedAt, response);
            Instant displayTime = response.updatedAt() != null ? response.updatedAt() : fetchedAt;
            String updatedAtFormatted = LOG_TIME_FORMATTER
                    .withZone(clock.getZone())
                    .format(displayTime);
            return FetchAttemptResult.success(snapshot, updatedAtFormatted);
        } catch (Exception ex) {
            log.warn("Failed to fetch gold price", ex);
            return FetchAttemptResult.failure(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
        }
    }

    private boolean pauseBeforeRetry(int attempt) {
        try {
            retrySleeper.pause(RETRY_DELAY);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("Gold price fetch retry interrupted on attempt {}", attempt, ex);
            return false;
        }
    }

    static boolean isMarketOpenUtc(ZonedDateTime utcNow) {
        DayOfWeek dayOfWeek = utcNow.getDayOfWeek();
        LocalTime time = utcNow.toLocalTime();
        if (dayOfWeek == DayOfWeek.SATURDAY) {
            return false;
        }
        if (dayOfWeek == DayOfWeek.FRIDAY && !time.isBefore(MARKET_WEEKEND_BOUNDARY_UTC)) {
            return false;
        }
        if (dayOfWeek == DayOfWeek.SUNDAY && time.isBefore(MARKET_WEEKEND_BOUNDARY_UTC)) {
            return false;
        }
        return !isGlobalGoldMarketHoliday(utcNow.toLocalDate());
    }

    static boolean isGlobalGoldMarketHoliday(LocalDate date) {
        int year = date.getYear();
        if (date.getMonth() == Month.JANUARY && date.getDayOfMonth() == 1) {
            return true;
        }
        if (date.getMonth() == Month.DECEMBER && date.getDayOfMonth() == 25) {
            return true;
        }
        LocalDate easterSunday = easterSunday(year);
        return date.equals(easterSunday.minusDays(2));
    }

    private static LocalDate easterSunday(int year) {
        int a = year % 19;
        int b = year / 100;
        int c = year % 100;
        int d = b / 4;
        int e = b % 4;
        int f = (b + 8) / 25;
        int g = (b - f + 1) / 3;
        int h = (19 * a + b - d - g + 15) % 30;
        int i = c / 4;
        int k = c % 4;
        int l = (32 + 2 * e + 2 * i - h - k) % 7;
        int m = (a + 11 * h + 22 * l) / 451;
        int month = (h + l - 7 * m + 114) / 31;
        int day = ((h + l - 7 * m + 114) % 31) + 1;
        return LocalDate.of(year, month, day);
    }

    private record FetchAttemptResult(GoldPriceSnapshot snapshot, String updatedAtFormatted, String failureDetail) {

        private static FetchAttemptResult success(GoldPriceSnapshot snapshot, String updatedAtFormatted) {
            return new FetchAttemptResult(snapshot, updatedAtFormatted, null);
        }

        private static FetchAttemptResult failure(String failureDetail) {
            return new FetchAttemptResult(null, null, failureDetail);
        }
    }
}
