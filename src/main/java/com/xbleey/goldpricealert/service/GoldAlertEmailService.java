package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.config.GoldAlertMailProperties;
import com.xbleey.goldpricealert.model.GoldApiResponse;
import com.xbleey.goldpricealert.model.GoldPriceSnapshot;
import jakarta.mail.internet.MimeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executor;

@Service
public class GoldAlertEmailService implements GoldAlertNotifier {

    private static final Logger log = LoggerFactory.getLogger(GoldAlertEmailService.class);
    private static final DateTimeFormatter REPORT_TIME_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final ZoneId BEIJING_ZONE = ZoneId.of("UTC+08:00");
    private static final String MAIL_LAST_SENT_AT_KEY = "gold:alert:mail:lastSentAt";
    private static final String MAIL_LAST_SENT_LEVEL_KEY = "gold:alert:mail:lastSentLevel";
    private static final String MAIL_LAST_SENT_AT_LEVEL_PREFIX = "gold:alert:mail:lastSentAt:level:";
    private static final String MAIL_SEND_LOCK_KEY = "gold:alert:mail:sendLock";
    private static final Duration MAIL_LOCK_TTL = Duration.ofSeconds(30);
    private static final Duration MIN_COOLDOWN_KEY_TTL = Duration.ofHours(24);

    private final JavaMailSender mailSender;
    private final GoldAlertMailProperties properties;
    private final Clock clock;
    private final StringRedisTemplate redisTemplate;
    private final GoldAlertLevelConfigStore configStore;
    private final GoldMailRecipientService mailRecipientService;
    private final Executor mailExecutor;
    private final Object sendLock = new Object();
    private final Map<String, Instant> lastSentAtByLevel = new HashMap<>();
    private Instant lastSentAt;
    private String lastSentLevelName;

    @Autowired
    public GoldAlertEmailService(
            JavaMailSender mailSender,
            GoldAlertMailProperties properties,
            Clock clock,
            StringRedisTemplate redisTemplate,
            GoldAlertLevelConfigStore configStore,
            GoldMailRecipientService mailRecipientService,
            @Qualifier("mailExecutor") Executor mailExecutor
    ) {
        this.mailSender = mailSender;
        this.properties = properties;
        this.clock = clock;
        this.redisTemplate = redisTemplate;
        this.configStore = configStore;
        this.mailRecipientService = mailRecipientService;
        this.mailExecutor = mailExecutor == null ? Runnable::run : mailExecutor;
    }

    public GoldAlertEmailService(
            JavaMailSender mailSender,
            GoldAlertMailProperties properties,
            Clock clock,
            StringRedisTemplate redisTemplate,
            GoldAlertLevelConfigStore configStore,
            GoldMailRecipientService mailRecipientService
    ) {
        this(mailSender, properties, clock, redisTemplate, configStore, mailRecipientService, Runnable::run);
    }

    public GoldAlertEmailService(
            JavaMailSender mailSender,
            GoldAlertMailProperties properties,
            Clock clock,
            GoldMailRecipientService mailRecipientService
    ) {
        this(mailSender, properties, clock, null, null, mailRecipientService, Runnable::run);
    }

    @Override
    public void notifyAlert(GoldAlertMessage message) {
        if (message == null || !meetsMinLevel(message)) {
            return;
        }
        mailExecutor.execute(() -> deliverAlert(message));
    }

    public void notifyThresholdAlert(GoldThresholdAlertMessage message) {
        if (message == null) {
            return;
        }
        mailExecutor.execute(() -> {
            EmailTargets targets = resolveEmailTargets();
            if (targets == null) {
                return;
            }
            String html = buildThresholdHtmlBody(message);
            sendEmailPerRecipient(targets, buildThresholdSubject(message), buildThresholdPlainText(message), html);
        });
    }

    public void notifyApiError(GoldApiErrorMessage message) {
        if (message == null) {
            return;
        }
        mailExecutor.execute(() -> {
            EmailTargets targets = resolveEmailTargets();
            if (targets == null) {
                return;
            }
            String html = buildApiErrorHtmlBody(message);
            sendEmailPerRecipient(targets, buildApiErrorSubject(), buildApiErrorPlainText(message), html);
        });
    }

    public void notifyApiResume(GoldApiResumeMessage message) {
        if (message == null) {
            return;
        }
        mailExecutor.execute(() -> {
            EmailTargets targets = resolveEmailTargets();
            if (targets == null) {
                return;
            }
            String html = buildApiResumeHtmlBody(message);
            sendEmailPerRecipient(targets, buildApiResumeSubject(), buildApiResumePlainText(message), html);
        });
    }

    private void deliverAlert(GoldAlertMessage message) {
        EmailTargets targets = resolveEmailTargets();
        if (targets == null) {
            return;
        }
        Instant now = message.alertTime() == null ? Instant.now(clock) : message.alertTime();
        synchronized (sendLock) {
            String lockToken = tryAcquireRedisSendLock();
            try {
                Duration cooldown = resolveCooldown(message);
                if (!isAllowedByCooldown(message, now, cooldown)) {
                    return;
                }
                String html = buildHtmlBody(message);
                boolean sent = sendEmailPerRecipient(targets, buildSubject(message), buildPlainText(message), html);
                if (sent) {
                    recordSent(message.levelName(), now, cooldown);
                }
            } finally {
                releaseRedisSendLock(lockToken);
            }
        }
    }

    private boolean meetsMinLevel(GoldAlertMessage message) {
        if (message == null || message.levelName() == null) {
            return false;
        }
        int messageRank = message.levelRank() > 0 ? message.levelRank() : resolveLevelRank(message.levelName());
        int minRank;
        try {
            minRank = properties.resolveMinLevelRank();
        } catch (Exception ex) {
            log.warn("Invalid gold.alert.mail.min-level, fallback to P1", ex);
            minRank = 1;
        }
        return messageRank >= minRank;
    }

    private boolean isAllowedByCooldown(GoldAlertMessage message, Instant now, Duration cooldown) {
        if (cooldown == null || cooldown.isZero() || cooldown.isNegative()) {
            return true;
        }
        // 同等级自身的冷却时间优先受保护，避免低等级发送改写 lastSentLevel 后被高等级绕过冷却
        Instant lastAtForLevel = resolveLastSentAtForLevel(message.levelName());
        if (lastAtForLevel != null) {
            Duration levelElapsed = Duration.between(lastAtForLevel, now);
            if (levelElapsed.compareTo(cooldown) < 0) {
                return false;
            }
        }
        int messageRank = message.levelRank() > 0 ? message.levelRank() : resolveLevelRank(message.levelName());
        String currentLastLevel = resolveLastSentLevelName();
        Instant currentLastAt = resolveLastSentAt();
        int currentLastRank = resolveLevelRank(currentLastLevel);
        boolean isLevelUp = currentLastLevel == null || messageRank > currentLastRank;
        if (isLevelUp || currentLastAt == null) {
            return true;
        }
        Instant baseline = lastAtForLevel != null ? lastAtForLevel : currentLastAt;
        Duration elapsed = Duration.between(baseline, now);
        return elapsed.compareTo(cooldown) >= 0;
    }

    private Duration resolveCooldown(GoldAlertMessage message) {
        if (message == null || message.levelName() == null || configStore == null) {
            return Duration.ZERO;
        }
        try {
            return configStore.findLevel(message.levelName())
                    .map(GoldAlertLevelConfig::cooldownDuration)
                    .orElse(Duration.ZERO);
        } catch (Exception ex) {
            log.warn("Failed to resolve cooldown for level {}, fallback to 0", message.levelName(), ex);
            return Duration.ZERO;
        }
    }

    private int resolveLevelRank(String levelName) {
        if (levelName == null || levelName.isBlank()) {
            return 0;
        }
        try {
            if (configStore != null) {
                return configStore.findLevel(levelName)
                        .map(GoldAlertLevelConfig::levelRank)
                        .orElseGet(() -> GoldAlertLevelName.rankOf(levelName));
            }
            return GoldAlertLevelName.rankOf(levelName);
        } catch (Exception ex) {
            return 0;
        }
    }

    private void recordSent(String levelName, Instant now, Duration cooldown) {
        lastSentAt = now;
        lastSentLevelName = levelName;
        if (levelName != null) {
            lastSentAtByLevel.put(levelName, now);
        }
        if (redisTemplate == null || now == null) {
            return;
        }
        Duration keyTtl = computeKeyTtl(cooldown);
        try {
            ValueOperations<String, String> ops = redisTemplate.opsForValue();
            if (ops == null) {
                return;
            }
            String epochMillis = String.valueOf(now.toEpochMilli());
            ops.set(MAIL_LAST_SENT_AT_KEY, epochMillis, keyTtl);
            if (levelName != null) {
                ops.set(MAIL_LAST_SENT_LEVEL_KEY, levelName, keyTtl);
                ops.set(MAIL_LAST_SENT_AT_LEVEL_PREFIX + levelName, epochMillis, keyTtl);
            }
        } catch (Exception ex) {
            log.warn("Failed to persist mail cooldown state to redis", ex);
        }
    }

    private Duration computeKeyTtl(Duration cooldown) {
        if (cooldown == null || cooldown.isZero() || cooldown.isNegative()) {
            return MIN_COOLDOWN_KEY_TTL;
        }
        Duration doubled = cooldown.multipliedBy(2);
        return doubled.compareTo(MIN_COOLDOWN_KEY_TTL) > 0 ? doubled : MIN_COOLDOWN_KEY_TTL;
    }

    private String tryAcquireRedisSendLock() {
        if (redisTemplate == null) {
            return null;
        }
        try {
            ValueOperations<String, String> ops = redisTemplate.opsForValue();
            if (ops == null) {
                return null;
            }
            String token = UUID.randomUUID().toString();
            Boolean acquired = ops.setIfAbsent(MAIL_SEND_LOCK_KEY, token, MAIL_LOCK_TTL);
            return Boolean.TRUE.equals(acquired) ? token : null;
        } catch (Exception ex) {
            log.debug("Could not acquire redis send lock", ex);
            return null;
        }
    }

    private void releaseRedisSendLock(String token) {
        if (token == null || redisTemplate == null) {
            return;
        }
        try {
            ValueOperations<String, String> ops = redisTemplate.opsForValue();
            if (ops != null && token.equals(ops.get(MAIL_SEND_LOCK_KEY))) {
                redisTemplate.delete(MAIL_SEND_LOCK_KEY);
            }
        } catch (Exception ex) {
            log.debug("Could not release redis send lock", ex);
        }
    }

    private Instant resolveLastSentAt() {
        if (redisTemplate == null) {
            return lastSentAt;
        }
        Instant cached = readInstantFromRedis(MAIL_LAST_SENT_AT_KEY);
        return cached != null ? cached : lastSentAt;
    }

    private String resolveLastSentLevelName() {
        if (redisTemplate == null) {
            return lastSentLevelName;
        }
        try {
            ValueOperations<String, String> ops = redisTemplate.opsForValue();
            if (ops == null) {
                return lastSentLevelName;
            }
            String cached = ops.get(MAIL_LAST_SENT_LEVEL_KEY);
            if (cached != null && !cached.isBlank()) {
                return cached.trim();
            }
        } catch (Exception ex) {
            log.warn("Failed to read mail cooldown level from redis", ex);
        }
        return lastSentLevelName;
    }

    private Instant resolveLastSentAtForLevel(String levelName) {
        if (levelName == null || levelName.isBlank()) {
            return null;
        }
        if (redisTemplate == null) {
            return lastSentAtByLevel.get(levelName);
        }
        Instant cached = readInstantFromRedis(MAIL_LAST_SENT_AT_LEVEL_PREFIX + levelName);
        return cached != null ? cached : lastSentAtByLevel.get(levelName);
    }

    private Instant readInstantFromRedis(String key) {
        try {
            ValueOperations<String, String> ops = redisTemplate.opsForValue();
            if (ops == null) {
                return null;
            }
            String cached = ops.get(key);
            if (cached == null || cached.isBlank()) {
                return null;
            }
            return Instant.ofEpochMilli(Long.parseLong(cached.trim()));
        } catch (Exception ex) {
            log.warn("Failed to read mail cooldown time from redis", ex);
            return null;
        }
    }

    private EmailTargets resolveEmailTargets() {
        String sender = normalize(properties.getSender());
        List<String> recipients = normalizeRecipients(mailRecipientService.listEnabledEmails());
        if (sender == null) {
            log.warn("Skip alert email: sender not configured");
            return null;
        }
        if (recipients.isEmpty()) {
            log.warn("Skip alert email: recipients not configured");
            return null;
        }
        return new EmailTargets(sender, recipients);
    }

    private boolean sendEmailPerRecipient(EmailTargets targets, String subject, String plainText, String htmlBody) {
        boolean hasHtml = htmlBody != null && !htmlBody.isBlank();
        int successCount = 0;
        for (String recipient : targets.recipients()) {
            try {
                MimeMessage mimeMessage = mailSender.createMimeMessage();
                MimeMessageHelper helper = new MimeMessageHelper(mimeMessage, hasHtml, StandardCharsets.UTF_8.name());
                helper.setFrom(targets.sender());
                helper.setTo(recipient);
                helper.setSubject(subject);
                if (hasHtml) {
                    helper.setText(plainText, htmlBody);
                } else {
                    helper.setText(plainText, false);
                }
                mailSender.send(mimeMessage);
                successCount++;
            } catch (Exception ex) {
                log.warn("Failed to send alert email to recipient {}", recipient, ex);
            }
        }
        return successCount > 0;
    }

    private String buildSubject(GoldAlertMessage message) {
        if (message == null) {
            return "Price Alert [?] - - - -";
        }
        return "Price Alert " + resolveDirectionTag(message)
                + " - " + safeValue(message.levelName())
                + " - " + formatPrice(message.latestPrice());
    }

    private String buildThresholdSubject(GoldThresholdAlertMessage message) {
        String direction = resolveThresholdDirection(message);
        return "Gold Price Alert " + direction + " " + formatPrice(message == null ? null : message.threshold());
    }

    private String buildApiErrorSubject() {
        return "Gold Price API ERROR";
    }

    private String buildApiResumeSubject() {
        return "Gold Price API RESUME";
    }

    private String resolveDirectionTag(GoldAlertMessage message) {
        if (message == null || message.changePercent() == null) {
            return "[?]";
        }
        int sign = message.changePercent().signum();
        if (sign > 0) {
            return "[↑]";
        }
        if (sign < 0) {
            return "[↓]";
        }
        return "[?]";
    }

    private String resolveThresholdDirection(GoldThresholdAlertMessage message) {
        if (message == null || message.direction() == null) {
            return "UNKNOWN";
        }
        return message.direction().subjectTag();
    }

    private String buildPlainText(GoldAlertMessage message) {
        StringBuilder builder = new StringBuilder();
        ZoneId zone = clock.getZone();
        builder.append("level: ").append(safeValue(message.levelName())).append('\n');
        builder.append("window=").append(formatDuration(message.window())).append('\n');
        builder.append("threshold=").append(formatPercent(message.thresholdPercent())).append("%").append('\n');
        builder.append("change=").append(formatPercent(message.changePercent())).append("%").append('\n');
        builder.append("price ").append(formatPrice(message.baselinePrice()))
                .append(" -> ").append(formatPrice(message.latestPrice())).append('\n');
        builder.append("time=").append(formatInstant(message.alertTime(), zone)).append('\n');
        builder.append("time (UTC+8)=").append(formatInstant(message.alertTime(), BEIJING_ZONE)).append('\n');
        builder.append("Generated at: ")
                .append(formatInstant(message.alertTime(), zone))
                .append(' ')
                .append(zone.getId())
                .append('\n')
                .append('\n');
        builder.append("Recent GoldPriceSnapshot (last ")
                .append(message.recentSnapshots() == null ? 0 : message.recentSnapshots().size())
                .append(")")
                .append('\n');
        appendPlainTextTable(builder, message.recentSnapshots(), zone, BEIJING_ZONE);
        return builder.toString();
    }

    private String buildThresholdPlainText(GoldThresholdAlertMessage message) {
        StringBuilder builder = new StringBuilder();
        ZoneId zone = clock.getZone();
        builder.append("Gold Price Threshold Alert").append('\n');
        builder.append("direction=").append(formatThresholdDirection(message)).append('\n');
        builder.append("price=").append(formatPrice(message == null ? null : message.price())).append('\n');
        builder.append("time=").append(formatInstant(message == null ? null : message.alertTime(), zone)).append('\n');
        builder.append("time (UTC+8)=")
                .append(formatInstant(message == null ? null : message.alertTime(), BEIJING_ZONE))
                .append('\n')
                .append('\n');
        builder.append("Recent GoldPriceSnapshot (last ")
                .append(message == null || message.recentSnapshots() == null ? 0 : message.recentSnapshots().size())
                .append(")")
                .append('\n');
        appendPlainTextTable(builder, message == null ? null : message.recentSnapshots(), zone, BEIJING_ZONE);
        return builder.toString();
    }

    private String buildApiErrorPlainText(GoldApiErrorMessage message) {
        StringBuilder builder = new StringBuilder();
        ZoneId zone = clock.getZone();
        boolean firstFailure = message.downtime() == null || message.downtime().isZero();
        builder.append("Gold Price API ERROR").append('\n');
        builder.append("time=").append(formatInstant(message.failureTime(), zone)).append('\n');
        builder.append("time (UTC+8)=").append(formatInstant(message.failureTime(), BEIJING_ZONE)).append('\n');
        builder.append("api=").append(safeValue(message.apiUrl())).append('\n');
        builder.append("error=").append(safeValue(message.errorDetail())).append('\n');
        builder.append("downtime=").append(formatDuration(message.downtime())).append('\n');
        builder.append("note=").append(firstFailure ? "API 首次探测失败" : "API 连续失败未恢复").append('\n');
        return builder.toString();
    }

    private String buildApiResumePlainText(GoldApiResumeMessage message) {
        StringBuilder builder = new StringBuilder();
        ZoneId zone = clock.getZone();
        builder.append("Gold Price API RESUME").append('\n');
        builder.append("resumeTime=").append(formatInstant(message.resumeTime(), zone)).append('\n');
        builder.append("resumeTime (UTC+8)=").append(formatInstant(message.resumeTime(), BEIJING_ZONE)).append('\n');
        builder.append("firstFailureTime=").append(formatInstant(message.firstFailureTime(), zone)).append('\n');
        builder.append("firstFailureTime (UTC+8)=").append(formatInstant(message.firstFailureTime(), BEIJING_ZONE)).append('\n');
        builder.append("downtime=").append(formatDuration(message.downtime())).append('\n');
        builder.append("api=").append(safeValue(message.apiUrl())).append('\n');
        return builder.toString();
    }

    private String buildHtmlBody(GoldAlertMessage message) {
        StringBuilder builder = new StringBuilder();
        ZoneId zone = clock.getZone();
        builder.append("<html><body>");
        builder.append("<h3><span style=\"color:#d32f2f;font-weight:bold;\">level: ")
                .append(escapeHtml(message.levelName()))
                .append("</span></h3>");
        builder.append("<h3>window=").append(escapeHtml(formatDuration(message.window()))).append("</h3>");
        builder.append("<h3>threshold=").append(escapeHtml(formatPercent(message.thresholdPercent())))
                .append("%</h3>");
        builder.append("<h3>change=").append(escapeHtml(formatPercent(message.changePercent()))).append("%</h3>");
        builder.append("<h3>price ")
                .append(escapeHtml(formatPrice(message.baselinePrice())))
                .append(" --&gt; ")
                .append(escapeHtml(formatPrice(message.latestPrice())))
                .append("</h3>");
        builder.append("<h3>time=")
                .append(escapeHtml(formatInstant(message.alertTime(), zone)))
                .append("</h3>");
        builder.append("<h3>time (UTC+8)=")
                .append(escapeHtml(formatInstant(message.alertTime(), BEIJING_ZONE)))
                .append("</h3>");
        builder.append("<p>Generated at: ")
                .append(escapeHtml(formatInstant(message.alertTime(), zone)))
                .append(' ')
                .append(escapeHtml(zone.getId()))
                .append("</p>");
        builder.append("<h3>Recent GoldPriceSnapshot (last ")
                .append(message.recentSnapshots() == null ? 0 : message.recentSnapshots().size())
                .append(")</h3>");
        appendHtmlTable(builder, message.recentSnapshots(), zone, BEIJING_ZONE);
        builder.append("</body></html>");
        return builder.toString();
    }

    private String buildThresholdHtmlBody(GoldThresholdAlertMessage message) {
        StringBuilder builder = new StringBuilder();
        ZoneId zone = clock.getZone();
        builder.append("<html><body>");
        builder.append("<h2>Gold Price Threshold Alert</h2>");
        builder.append("<h3>direction=")
                .append(escapeHtml(formatThresholdDirection(message)))
                .append("</h3>");
        builder.append("<h3>price=")
                .append(escapeHtml(formatPrice(message == null ? null : message.price())))
                .append("</h3>");
        builder.append("<h3>time=")
                .append(escapeHtml(formatInstant(message == null ? null : message.alertTime(), zone)))
                .append("</h3>");
        builder.append("<h3>time (UTC+8)=")
                .append(escapeHtml(formatInstant(message == null ? null : message.alertTime(), BEIJING_ZONE)))
                .append("</h3>");
        builder.append("<h3>Recent GoldPriceSnapshot (last ")
                .append(message == null || message.recentSnapshots() == null ? 0 : message.recentSnapshots().size())
                .append(")</h3>");
        appendHtmlTable(builder, message == null ? null : message.recentSnapshots(), zone, BEIJING_ZONE);
        builder.append("</body></html>");
        return builder.toString();
    }

    private String buildApiErrorHtmlBody(GoldApiErrorMessage message) {
        StringBuilder builder = new StringBuilder();
        ZoneId zone = clock.getZone();
        boolean firstFailure = message.downtime() == null || message.downtime().isZero();
        builder.append("<html><body>");
        builder.append("<h2>Gold Price API ERROR</h2>");
        builder.append("<p>time=").append(escapeHtml(formatInstant(message.failureTime(), zone))).append("</p>");
        builder.append("<p>time (UTC+8)=").append(escapeHtml(formatInstant(message.failureTime(), BEIJING_ZONE))).append("</p>");
        builder.append("<p>api=").append(escapeHtml(safeValue(message.apiUrl()))).append("</p>");
        builder.append("<p>error=").append(escapeHtml(safeValue(message.errorDetail()))).append("</p>");
        builder.append("<p><span style=\"color:#d32f2f;font-weight:bold;\">")
                .append(firstFailure ? "状态: API 首次探测失败 (" : "已连续失败时长: ")
                .append(escapeHtml(formatDuration(message.downtime())))
                .append(firstFailure ? ")" : "")
                .append("</span></p>");
        builder.append("</body></html>");
        return builder.toString();
    }

    private String buildApiResumeHtmlBody(GoldApiResumeMessage message) {
        StringBuilder builder = new StringBuilder();
        ZoneId zone = clock.getZone();
        builder.append("<html><body>");
        builder.append("<h2>Gold Price API RESUME</h2>");
        builder.append("<p>resumeTime=").append(escapeHtml(formatInstant(message.resumeTime(), zone))).append("</p>");
        builder.append("<p>resumeTime (UTC+8)=").append(escapeHtml(formatInstant(message.resumeTime(), BEIJING_ZONE))).append("</p>");
        builder.append("<p>firstFailureTime=").append(escapeHtml(formatInstant(message.firstFailureTime(), zone))).append("</p>");
        builder.append("<p>firstFailureTime (UTC+8)=").append(escapeHtml(formatInstant(message.firstFailureTime(), BEIJING_ZONE))).append("</p>");
        builder.append("<p>downtime=").append(escapeHtml(formatDuration(message.downtime()))).append("</p>");
        builder.append("<p>api=").append(escapeHtml(safeValue(message.apiUrl()))).append("</p>");
        builder.append("</body></html>");
        return builder.toString();
    }

    private void appendPlainTextTable(
            StringBuilder builder,
            List<GoldPriceSnapshot> recentSnapshots,
            ZoneId zone,
            ZoneId updatedAtZone
    ) {
        builder.append(String.format(
                "# | price | updatedAt (%s) | fetchedAt (Z) | symbol | name",
                updatedAtZone.getId()
        )).append('\n');
        builder.append("---|---|---|---|---|---").append('\n');
        if (recentSnapshots != null) {
            int index = 1;
            for (GoldPriceSnapshot snapshot : recentSnapshots) {
                GoldApiResponse response = snapshot == null ? null : snapshot.response();
                builder.append(index).append(" | ")
                        .append(formatPrice(snapshot)).append(" | ")
                        .append(formatInstant(response == null ? null : response.updatedAt(), updatedAtZone)).append(" | ")
                        .append(formatInstant(snapshot == null ? null : snapshot.fetchedAt(), zone)).append(" | ")
                        .append(safeValue(response == null ? null : response.symbol())).append(" | ")
                        .append(safeValue(response == null ? null : response.name()))
                        .append('\n');
                index++;
            }
        }
    }

    private void appendHtmlTable(
            StringBuilder builder,
            List<GoldPriceSnapshot> recentSnapshots,
            ZoneId zone,
            ZoneId updatedAtZone
    ) {
        builder.append("<table style=\"border-collapse:collapse;width:100%;\">");
        builder.append("<thead><tr style=\"background-color:#e0e0e0;\">")
                .append("<th style=\"border:1px solid #ddd;padding:8px;\">#</th>")
                .append("<th style=\"border:1px solid #ddd;padding:8px;\">price</th>")
                .append("<th style=\"border:1px solid #ddd;padding:8px;\">updatedAt (")
                .append(escapeHtml(updatedAtZone.getId()))
                .append(")</th>")
                .append("<th style=\"border:1px solid #ddd;padding:8px;\">fetchedAt (Z)</th>")
                .append("<th style=\"border:1px solid #ddd;padding:8px;\">symbol</th>")
                .append("<th style=\"border:1px solid #ddd;padding:8px;\">name</th>")
                .append("</tr></thead><tbody>");
        if (recentSnapshots != null) {
            int index = 1;
            for (GoldPriceSnapshot snapshot : recentSnapshots) {
                String rowColor = (index % 2 == 0) ? "#f5f5f5" : "#ffffff";
                GoldApiResponse response = snapshot == null ? null : snapshot.response();
                builder.append("<tr style=\"background-color:").append(rowColor).append(";\">")
                        .append("<td style=\"border:1px solid #ddd;padding:8px;\">").append(index).append("</td>")
                        .append("<td style=\"border:1px solid #ddd;padding:8px;\">")
                        .append(escapeHtml(formatPrice(snapshot)))
                        .append("</td>")
                        .append("<td style=\"border:1px solid #ddd;padding:8px;\">")
                        .append(escapeHtml(formatInstant(response == null ? null : response.updatedAt(), updatedAtZone)))
                        .append("</td>")
                        .append("<td style=\"border:1px solid #ddd;padding:8px;\">")
                        .append(escapeHtml(formatInstant(snapshot == null ? null : snapshot.fetchedAt(), zone)))
                        .append("</td>")
                        .append("<td style=\"border:1px solid #ddd;padding:8px;\">")
                        .append(escapeHtml(safeValue(response == null ? null : response.symbol())))
                        .append("</td>")
                        .append("<td style=\"border:1px solid #ddd;padding:8px;\">")
                        .append(escapeHtml(safeValue(response == null ? null : response.name())))
                        .append("</td>")
                        .append("</tr>");
                index++;
            }
        }
        builder.append("</tbody></table>");
    }

    private String formatInstant(Instant instant, ZoneId zone) {
        if (instant == null) {
            return "-";
        }
        return REPORT_TIME_FORMATTER.withZone(zone).format(instant);
    }

    private String formatPrice(GoldPriceSnapshot snapshot) {
        if (snapshot == null) {
            return "-";
        }
        return formatPrice(snapshot.price());
    }

    private String formatPrice(BigDecimal price) {
        return price == null ? "-" : price.toPlainString();
    }

    private String formatThresholdDirection(GoldThresholdAlertMessage message) {
        if (message == null) {
            return "UNKNOWN";
        }
        String direction = resolveThresholdDirection(message);
        return direction + " " + formatPrice(message.threshold());
    }

    private String safeValue(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }

    private String escapeHtml(String value) {
        if (value == null) {
            return "-";
        }
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private String formatPercent(BigDecimal value) {
        if (value == null) {
            return "-";
        }
        return value.setScale(4, RoundingMode.HALF_UP).toPlainString();
    }

    static String formatDuration(Duration duration) {
        if (duration == null) {
            return "-";
        }
        long totalSeconds = Math.max(0L, duration.getSeconds());
        long hours = totalSeconds / 3600;
        long minutes = (totalSeconds % 3600) / 60;
        long seconds = totalSeconds % 60;
        StringBuilder sb = new StringBuilder();
        if (hours > 0) {
            sb.append(hours).append("h");
        }
        if (minutes > 0) {
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            sb.append(minutes).append("m");
        }
        if (seconds > 0 || sb.isEmpty()) {
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            sb.append(seconds).append("s");
        }
        return sb.toString();
    }

    private String normalize(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private List<String> normalizeRecipients(List<String> recipients) {
        if (recipients == null) {
            return List.of();
        }
        return recipients.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .toList();
    }

    private record EmailTargets(String sender, List<String> recipients) {
    }
}
