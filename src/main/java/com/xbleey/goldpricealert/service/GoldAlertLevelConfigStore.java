package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.enums.GoldAlertLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Service
public class GoldAlertLevelConfigStore {

    private static final Logger log = LoggerFactory.getLogger(GoldAlertLevelConfigStore.class);
    private static final String ALERT_LEVEL_CONFIG_KEY = "gold:alert:levels:config";
    private static final String ALERT_LEVEL_LOCK_KEY = "gold:alert:levels:lock";
    private static final Duration LOCAL_CACHE_TTL = Duration.ofSeconds(5);
    private static final Duration REDIS_LOCK_TTL = Duration.ofSeconds(5);
    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final BigDecimal TEN = BigDecimal.TEN;
    private static final TypeReference<List<GoldAlertLevelConfig>> LEVEL_LIST_TYPE =
            new TypeReference<>() {
            };

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final Object lock = new Object();
    private volatile CachedLevels localCache;
    private volatile List<GoldAlertLevelConfig> lastKnownGood;

    @Autowired
    public GoldAlertLevelConfigStore(StringRedisTemplate redisTemplate, ObjectMapper objectMapper, Clock clock) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public GoldAlertLevelConfigStore(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this(redisTemplate, objectMapper, Clock.systemUTC());
    }

    public List<GoldAlertLevelConfig> listLevels() {
        CachedLevels cached = localCache;
        Instant now = clock.instant();
        if (cached != null && cached.expiresAt().isAfter(now)) {
            return cached.levels();
        }
        synchronized (lock) {
            cached = localCache;
            now = clock.instant();
            if (cached != null && cached.expiresAt().isAfter(now)) {
                return cached.levels();
            }
            return loadOrBootstrap(true);
        }
    }

    public Optional<GoldAlertLevelConfig> findLevel(String levelName) {
        String normalized = normalizeLevelName(levelName);
        return listLevels().stream()
                .filter(config -> config.levelName().equals(normalized))
                .findFirst();
    }

    public GoldAlertLevelConfig getLevel(String levelName) {
        String normalized = normalizeLevelName(levelName);
        return findLevel(normalized)
                .orElseThrow(() -> new NoSuchElementException("level not found: " + normalized));
    }

    public GoldAlertLevelConfig createLevel(
            String levelName,
            BigDecimal thresholdPercent,
            Integer windowMinutes,
            Integer cooldownMinutes
    ) {
        synchronized (lock) {
            String normalized = normalizeLevelName(levelName);
            int rank = GoldAlertLevelName.rankOf(normalized);
            if (rank <= 5) {
                throw new IllegalArgumentException("P1~P5 are reserved and cannot be created");
            }
            GoldAlertLevelConfig created = buildConfig(normalized, thresholdPercent, windowMinutes, cooldownMinutes);
            return executeWithRedisLock(() -> {
                List<GoldAlertLevelConfig> current = loadOrBootstrapForMutation();
                if (containsLevel(current, normalized)) {
                    throw new IllegalArgumentException("level already exists: " + normalized);
                }
                List<GoldAlertLevelConfig> updated = new ArrayList<>(current);
                updated.add(created);
                updated.sort(Comparator.comparingInt(GoldAlertLevelConfig::levelRank));
                List<GoldAlertLevelConfig> snapshot = List.copyOf(updated);
                persist(snapshot);
                updateLocalCache(snapshot);
                return created;
            });
        }
    }

    public GoldAlertLevelConfig updateLevel(
            String levelName,
            BigDecimal thresholdPercent,
            Integer windowMinutes,
            Integer cooldownMinutes
    ) {
        synchronized (lock) {
            String normalized = normalizeLevelName(levelName);
            GoldAlertLevelConfig replacement = buildConfig(normalized, thresholdPercent, windowMinutes, cooldownMinutes);
            return executeWithRedisLock(() -> {
                List<GoldAlertLevelConfig> current = loadOrBootstrapForMutation();
                if (!containsLevel(current, normalized)) {
                    throw new NoSuchElementException("level not found: " + normalized);
                }
                List<GoldAlertLevelConfig> updated = new ArrayList<>(current.size());
                for (GoldAlertLevelConfig config : current) {
                    if (config.levelName().equals(normalized)) {
                        updated.add(replacement);
                    } else {
                        updated.add(config);
                    }
                }
                updated.sort(Comparator.comparingInt(GoldAlertLevelConfig::levelRank));
                List<GoldAlertLevelConfig> snapshot = List.copyOf(updated);
                persist(snapshot);
                updateLocalCache(snapshot);
                return replacement;
            });
        }
    }

    public boolean deleteLevel(String levelName) {
        synchronized (lock) {
            String normalized = normalizeLevelName(levelName);
            int rank = GoldAlertLevelName.rankOf(normalized);
            if (rank <= 5) {
                throw new IllegalArgumentException("P1~P5 are fixed and cannot be deleted");
            }
            return executeWithRedisLock(() -> {
                List<GoldAlertLevelConfig> current = loadOrBootstrapForMutation();
                List<GoldAlertLevelConfig> updated = current.stream()
                        .filter(config -> !config.levelName().equals(normalized))
                        .toList();
                if (updated.size() == current.size()) {
                    return false;
                }
                List<GoldAlertLevelConfig> snapshot = List.copyOf(updated);
                persist(snapshot);
                updateLocalCache(snapshot);
                return true;
            });
        }
    }

    private boolean containsLevel(List<GoldAlertLevelConfig> configs, String levelName) {
        return configs.stream().anyMatch(config -> config.levelName().equals(levelName));
    }

    private GoldAlertLevelConfig buildConfig(
            String levelName,
            BigDecimal thresholdPercent,
            Integer windowMinutes,
            Integer cooldownMinutes
    ) {
        BigDecimal normalizedThreshold = validateAndNormalizeThreshold(thresholdPercent);
        int window = validatePositiveMinutes(windowMinutes, "window");
        int cooldown = validateNonNegativeMinutes(cooldownMinutes, "cooldown");
        int rank = GoldAlertLevelName.rankOf(levelName);
        return new GoldAlertLevelConfig(
                levelName,
                rank,
                normalizedThreshold,
                window,
                cooldown,
                rank <= 5
        );
    }

    private int validatePositiveMinutes(Integer value, String fieldName) {
        if (value == null) {
            throw new IllegalArgumentException(fieldName + " must not be null");
        }
        if (value <= 0) {
            throw new IllegalArgumentException(fieldName + " must be > 0");
        }
        return value;
    }

    private int validateNonNegativeMinutes(Integer value, String fieldName) {
        if (value == null) {
            throw new IllegalArgumentException(fieldName + " must not be null");
        }
        if (value < 0) {
            throw new IllegalArgumentException(fieldName + " must be >= 0");
        }
        return value;
    }

    private BigDecimal validateAndNormalizeThreshold(BigDecimal thresholdPercent) {
        if (thresholdPercent == null) {
            throw new IllegalArgumentException("thresholdPercent must not be null");
        }
        if (thresholdPercent.compareTo(ZERO) <= 0 || thresholdPercent.compareTo(TEN) > 0) {
            throw new IllegalArgumentException("thresholdPercent must be > 0 and <= 10");
        }
        BigDecimal normalized = thresholdPercent.stripTrailingZeros();
        if (normalized.scale() > 2) {
            throw new IllegalArgumentException("thresholdPercent scale must be <= 2");
        }
        return normalized;
    }

    private String normalizeLevelName(String levelName) {
        String normalized = GoldAlertLevelName.normalize(levelName);
        if (!GoldAlertLevelName.isValid(normalized)) {
            throw new IllegalArgumentException("invalid levelName, expected P1~P" + GoldAlertLevelName.MAX_RANK + ": " + levelName);
        }
        return normalized;
    }

    private List<GoldAlertLevelConfig> loadOrBootstrapForMutation() {
        return loadOrBootstrap(false);
    }

    private List<GoldAlertLevelConfig> loadOrBootstrap(boolean allowFallbackOnRedisError) {
        RedisReadResult readResult = readRawFromRedis();
        if (readResult.status() == ReadStatus.ERROR) {
            if (!allowFallbackOnRedisError) {
                throw new IllegalStateException("failed to read alert level config from redis", readResult.error());
            }
            // Redis 读取异常时禁止回写默认值，防止瞬断恢复后覆盖用户自定义配置
            List<GoldAlertLevelConfig> fallback = lastKnownGood != null ? lastKnownGood : defaultConfigs();
            return fallback;
        }
        if (readResult.status() == ReadStatus.MISSING) {
            List<GoldAlertLevelConfig> defaults = defaultConfigs();
            persist(defaults);
            updateLocalCache(defaults);
            return defaults;
        }
        try {
            List<GoldAlertLevelConfig> parsed = objectMapper.readValue(readResult.payload(), LEVEL_LIST_TYPE);
            List<GoldAlertLevelConfig> canonical = canonicalize(parsed);
            if (!Objects.equals(canonical, parsed)) {
                persist(canonical);
            }
            updateLocalCache(canonical);
            return canonical;
        } catch (Exception ex) {
            log.warn("Failed to parse alert level config from redis, reinitializing defaults", ex);
            List<GoldAlertLevelConfig> defaults = defaultConfigs();
            persist(defaults);
            updateLocalCache(defaults);
            return defaults;
        }
    }

    private RedisReadResult readRawFromRedis() {
        try {
            String cached = redisTemplate.opsForValue().get(ALERT_LEVEL_CONFIG_KEY);
            if (cached == null || cached.isBlank()) {
                return new RedisReadResult(ReadStatus.MISSING, null, null);
            }
            return new RedisReadResult(ReadStatus.FOUND, cached, null);
        } catch (Exception ex) {
            log.warn("Failed to read alert level config from redis", ex);
            return new RedisReadResult(ReadStatus.ERROR, null, ex);
        }
    }

    private List<GoldAlertLevelConfig> canonicalize(List<GoldAlertLevelConfig> raw) {
        Map<String, GoldAlertLevelConfig> merged = new LinkedHashMap<>();
        if (raw != null) {
            for (GoldAlertLevelConfig config : raw) {
                if (config == null || config.levelName() == null) {
                    continue;
                }
                String normalized = GoldAlertLevelName.normalize(config.levelName());
                if (!GoldAlertLevelName.isValid(normalized)) {
                    continue;
                }
                if (!isConfigValid(config)) {
                    continue;
                }
                int rank = GoldAlertLevelName.rankOf(normalized);
                merged.put(normalized, new GoldAlertLevelConfig(
                        normalized,
                        rank,
                        config.thresholdPercent().stripTrailingZeros(),
                        config.windowMinutes(),
                        config.cooldownMinutes(),
                        rank <= 5
                ));
            }
        }
        for (GoldAlertLevelConfig defaults : defaultConfigs()) {
            merged.putIfAbsent(defaults.levelName(), defaults);
        }
        return merged.values().stream()
                .sorted(Comparator.comparingInt(GoldAlertLevelConfig::levelRank))
                .toList();
    }

    private boolean isConfigValid(GoldAlertLevelConfig config) {
        try {
            validateAndNormalizeThreshold(config.thresholdPercent());
            validatePositiveMinutes(config.windowMinutes(), "window");
            validateNonNegativeMinutes(config.cooldownMinutes(), "cooldown");
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private List<GoldAlertLevelConfig> defaultConfigs() {
        List<GoldAlertLevelConfig> defaults = new ArrayList<>();
        for (GoldAlertLevel level : GoldAlertLevel.values()) {
            int rank = GoldAlertLevelName.rankOf(level.getLevelName());
            defaults.add(new GoldAlertLevelConfig(
                    level.getLevelName(),
                    rank,
                    level.getThresholdPercent().stripTrailingZeros(),
                    (int) level.getWindow().toMinutes(),
                    level.getDefaultCooldownMinutes(),
                    true
            ));
        }
        defaults.sort(Comparator.comparingInt(GoldAlertLevelConfig::levelRank));
        return List.copyOf(defaults);
    }

    private void updateLocalCache(List<GoldAlertLevelConfig> levels) {
        lastKnownGood = levels;
        localCache = new CachedLevels(levels, clock.instant().plus(LOCAL_CACHE_TTL));
    }

    private void persist(List<GoldAlertLevelConfig> configs) {
        try {
            redisTemplate.opsForValue().set(ALERT_LEVEL_CONFIG_KEY, objectMapper.writeValueAsString(configs));
        } catch (Exception ex) {
            throw new IllegalStateException("failed to persist alert level config to redis", ex);
        }
    }

    private <T> T executeWithRedisLock(java.util.function.Supplier<T> action) {
        String lockToken = tryAcquireRedisLock();
        try {
            return action.get();
        } finally {
            releaseRedisLock(lockToken);
        }
    }

    private String tryAcquireRedisLock() {
        try {
            ValueOperations<String, String> ops = redisTemplate.opsForValue();
            if (ops == null) {
                return null;
            }
            String token = UUID.randomUUID().toString();
            Boolean acquired = ops.setIfAbsent(ALERT_LEVEL_LOCK_KEY, token, REDIS_LOCK_TTL);
            return Boolean.TRUE.equals(acquired) ? token : null;
        } catch (Exception ex) {
            log.debug("Could not acquire redis lock for alert level config mutation", ex);
            return null;
        }
    }

    private void releaseRedisLock(String token) {
        if (token == null) {
            return;
        }
        try {
            ValueOperations<String, String> ops = redisTemplate.opsForValue();
            if (ops != null && token.equals(ops.get(ALERT_LEVEL_LOCK_KEY))) {
                redisTemplate.delete(ALERT_LEVEL_LOCK_KEY);
            }
        } catch (Exception ex) {
            log.debug("Could not release redis lock for alert level config mutation", ex);
        }
    }

    private enum ReadStatus {
        FOUND,
        MISSING,
        ERROR
    }

    private record RedisReadResult(ReadStatus status, String payload, Exception error) {
    }

    private record CachedLevels(List<GoldAlertLevelConfig> levels, Instant expiresAt) {
    }
}
