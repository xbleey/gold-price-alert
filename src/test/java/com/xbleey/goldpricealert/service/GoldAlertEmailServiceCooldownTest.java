package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.config.GoldAlertMailProperties;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GoldAlertEmailServiceCooldownTest {

    private static final Instant T0 = Instant.parse("2026-05-01T10:00:00Z");

    @Test
    void failedMailSendDoesNotConsumeCooldown() {
        Fixture f = newFixture(List.of("a@example.com"));
        doThrow(new MailSendException("smtp down"))
                .doNothing()
                .when(f.mailSender).send(any(MimeMessage.class));

        f.service.notifyAlert(alert("P3", 3, T0));
        // Second attempt 1 minute later (still inside P3's 10m cooldown) must succeed because first failed
        f.service.notifyAlert(alert("P3", 3, T0.plus(Duration.ofMinutes(1))));
        // Third attempt 2 minutes later should now be suppressed by cooldown
        f.service.notifyAlert(alert("P3", 3, T0.plus(Duration.ofMinutes(2))));

        verify(f.mailSender, times(2)).send(any(MimeMessage.class));
    }

    @Test
    void missingRecipientsDoesNotConsumeCooldown() {
        Fixture f = newFixture(List.of());

        f.service.notifyAlert(alert("P3", 3, T0));
        when(f.recipientService.listEnabledEmails()).thenReturn(List.of("a@example.com"));
        f.service.notifyAlert(alert("P3", 3, T0.plus(Duration.ofMinutes(1))));

        verify(f.mailSender, times(1)).send(any(MimeMessage.class));
    }

    @Test
    void lowerLevelSendDoesNotAllowHigherLevelToBypassItsOwnCooldown() {
        Fixture f = newFixture(List.of("a@example.com"));
        // P4 cooldown = 30m, P3 cooldown = 10m
        when(f.configStore.findLevel("P4")).thenReturn(Optional.of(
                new GoldAlertLevelConfig("P4", 4, new BigDecimal("1.00"), 60, 30, true)
        ));
        when(f.configStore.findLevel("P3")).thenReturn(Optional.of(
                new GoldAlertLevelConfig("P3", 3, new BigDecimal("0.60"), 15, 10, true)
        ));

        // 10:00 -> P4 sends
        f.service.notifyAlert(alert("P4", 4, T0));
        // 10:11 -> P3 sends (11m >= 10m), updating lastSentLevel to P3
        f.service.notifyAlert(alert("P3", 3, T0.plus(Duration.ofMinutes(11))));
        // 10:12 -> P4 triggers again (only 12m since last P4, still inside P4's 30m cooldown!) -> MUST BE SUPPRESSED
        f.service.notifyAlert(alert("P4", 4, T0.plus(Duration.ofMinutes(12))));
        // 10:31 -> P4 cooldown elapsed (31m >= 30m) -> sends
        f.service.notifyAlert(alert("P4", 4, T0.plus(Duration.ofMinutes(31))));

        verify(f.mailSender, times(3)).send(any(MimeMessage.class));
    }

    @Test
    void genuineEscalationSendsImmediatelyWhenHigherLevelNotInOwnCooldown() {
        Fixture f = newFixture(List.of("a@example.com"));

        // 10:00 -> P3 sends (cooldown 10m)
        f.service.notifyAlert(alert("P3", 3, T0));
        // 10:02 -> P4 has never sent before and P4 > P3 -> sends immediately
        f.service.notifyAlert(alert("P4", 4, T0.plus(Duration.ofMinutes(2))));

        verify(f.mailSender, times(2)).send(any(MimeMessage.class));
    }

    @Test
    void sendsSeparatelyPerRecipientAndIsolatesFailures() {
        Fixture f = newFixture(List.of("bad@example.com", "good@example.com"));
        List<String> sentTo = new ArrayList<>();
        doAnswer(invocation -> {
            MimeMessage msg = invocation.getArgument(0, MimeMessage.class);
            String recipient = msg.getAllRecipients()[0].toString();
            if ("bad@example.com".equals(recipient)) {
                throw new MailSendException("invalid address");
            }
            sentTo.add(recipient);
            return null;
        }).when(f.mailSender).send(any(MimeMessage.class));

        f.service.notifyAlert(alert("P3", 3, T0));

        assertThat(sentTo).containsExactly("good@example.com");
        assertThat(f.redisValues).containsKey("gold:alert:mail:lastSentAt:level:P3");
        assertThat(f.redisTtls.get("gold:alert:mail:lastSentAt:level:P3")).isNotNull();
    }

    @Test
    void dropsAlertBelowMinLevel() {
        Fixture f = newFixture(List.of("a@example.com"));

        f.service.notifyAlert(alert("P2", 2, T0));

        verify(f.mailSender, never()).send(any(MimeMessage.class));
    }

    private GoldAlertMessage alert(String level, int rank, Instant time) {
        return new GoldAlertMessage(
                level,
                rank,
                "alert",
                time,
                Duration.ofMinutes(15),
                new BigDecimal("0.60"),
                new BigDecimal("0.85"),
                new BigDecimal("3000.00"),
                new BigDecimal("3025.50"),
                List.of()
        );
    }

    private Fixture newFixture(List<String> recipients) {
        JavaMailSender mailSender = mock(JavaMailSender.class);
        when(mailSender.createMimeMessage()).thenAnswer(inv -> new MimeMessage(Session.getInstance(new Properties())));

        GoldAlertMailProperties properties = new GoldAlertMailProperties();
        properties.setSender("sender@example.com");
        properties.setMinLevel("P3");

        GoldMailRecipientService recipientService = mock(GoldMailRecipientService.class);
        when(recipientService.listEnabledEmails()).thenReturn(recipients);

        GoldAlertLevelConfigStore configStore = mock(GoldAlertLevelConfigStore.class);
        when(configStore.findLevel("P3")).thenReturn(Optional.of(
                new GoldAlertLevelConfig("P3", 3, new BigDecimal("0.60"), 15, 10, true)
        ));
        when(configStore.findLevel("P4")).thenReturn(Optional.of(
                new GoldAlertLevelConfig("P4", 4, new BigDecimal("1.00"), 60, 5, true)
        ));

        Map<String, String> redisValues = new ConcurrentHashMap<>();
        Map<String, Duration> redisTtls = new ConcurrentHashMap<>();
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenAnswer(inv -> redisValues.get(inv.getArgument(0, String.class)));
        doAnswer(inv -> {
            String key = inv.getArgument(0, String.class);
            String val = inv.getArgument(1, String.class);
            Duration ttl = inv.getArgument(2, Duration.class);
            redisValues.put(key, val);
            redisTtls.put(key, ttl);
            return null;
        }).when(ops).set(anyString(), anyString(), any(Duration.class));
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenAnswer(inv -> {
            String key = inv.getArgument(0, String.class);
            String val = inv.getArgument(1, String.class);
            return redisValues.putIfAbsent(key, val) == null;
        });
        when(redisTemplate.delete(anyString())).thenAnswer(inv -> redisValues.remove(inv.getArgument(0, String.class)) != null);

        GoldAlertEmailService service = new GoldAlertEmailService(
                mailSender,
                properties,
                Clock.fixed(T0, ZoneOffset.UTC),
                redisTemplate,
                configStore,
                recipientService,
                Runnable::run
        );
        return new Fixture(service, mailSender, recipientService, configStore, redisValues, redisTtls);
    }

    private record Fixture(
            GoldAlertEmailService service,
            JavaMailSender mailSender,
            GoldMailRecipientService recipientService,
            GoldAlertLevelConfigStore configStore,
            Map<String, String> redisValues,
            Map<String, Duration> redisTtls
    ) {
    }
}
