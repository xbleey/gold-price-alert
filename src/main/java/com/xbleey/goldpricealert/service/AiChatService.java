package com.xbleey.goldpricealert.service;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xbleey.goldpricealert.config.AiChatProperties;
import com.xbleey.goldpricealert.model.AiChatMessage;
import com.xbleey.goldpricealert.model.AiChatSession;
import com.xbleey.goldpricealert.model.GoldAlertHistory;
import com.xbleey.goldpricealert.model.GoldPriceSnapshot;
import com.xbleey.goldpricealert.repository.AiChatMessageStore;
import com.xbleey.goldpricealert.repository.AiChatSessionStore;
import com.xbleey.goldpricealert.repository.GoldAlertHistoryStore;
import okhttp3.Call;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class AiChatService {

    private static final Logger log = LoggerFactory.getLogger(AiChatService.class);
    private static final int RECENT_ALERT_PROMPT_LIMIT = 5;
    private static final int MAX_TITLE_LENGTH = 120;

    private final AiChatSessionStore sessionStore;
    private final AiChatMessageStore messageStore;
    private final AiChatPersistenceService persistenceService;
    private final DeepSeekChatClient deepSeekChatClient;
    private final AiChatPromptBuilder promptBuilder;
    private final GoldPriceHistory goldPriceHistory;
    private final GoldThresholdStore thresholdStore;
    private final GoldAlertHistoryStore alertHistoryStore;
    private final AiChatProperties properties;
    private final Clock clock;
    private final Executor streamExecutor;
    private final Set<String> inFlightSessions = ConcurrentHashMap.newKeySet();

    @Autowired
    public AiChatService(
            AiChatSessionStore sessionStore,
            AiChatMessageStore messageStore,
            AiChatPersistenceService persistenceService,
            DeepSeekChatClient deepSeekChatClient,
            AiChatPromptBuilder promptBuilder,
            GoldPriceHistory goldPriceHistory,
            GoldThresholdStore thresholdStore,
            GoldAlertHistoryStore alertHistoryStore,
            AiChatProperties properties,
            Clock clock,
            @Qualifier("aiChatStreamExecutor") Executor streamExecutor
    ) {
        this.sessionStore = sessionStore;
        this.messageStore = messageStore;
        this.persistenceService = persistenceService;
        this.deepSeekChatClient = deepSeekChatClient;
        this.promptBuilder = promptBuilder;
        this.goldPriceHistory = goldPriceHistory;
        this.thresholdStore = thresholdStore;
        this.alertHistoryStore = alertHistoryStore;
        this.properties = properties;
        this.clock = clock;
        this.streamExecutor = streamExecutor;
    }

    public AiChatService(
            AiChatSessionStore sessionStore,
            AiChatMessageStore messageStore,
            DeepSeekChatClient deepSeekChatClient,
            AiChatPromptBuilder promptBuilder,
            GoldPriceHistory goldPriceHistory,
            AiChatProperties properties,
            Clock clock,
            Executor streamExecutor
    ) {
        this(
                sessionStore,
                messageStore,
                new AiChatPersistenceService(sessionStore, messageStore),
                deepSeekChatClient,
                promptBuilder,
                goldPriceHistory,
                null,
                GoldAlertHistoryStore.noop(),
                properties,
                clock,
                streamExecutor
        );
    }

    public ChatResponse chat(Long userId, String sessionId, String message) {
        ChatContext context = prepareContext(userId, sessionId, message);
        String activeSessionId = context.session().getSessionId();
        acquireSessionSlot(activeSessionId);
        try {
            Instant userCreatedAt = clock.instant();
            DeepSeekChatClient.ChatResult result = deepSeekChatClient.chat(context.messages());
            Instant assistantCreatedAt = clock.instant();
            persistenceService.persistCompletedRound(
                    context.session(),
                    context.newSession(),
                    context.userMessage(),
                    result,
                    properties.getModel(),
                    userCreatedAt,
                    assistantCreatedAt
            );
            return new ChatResponse(
                    activeSessionId,
                    result.content(),
                    result.finishReason(),
                    result.usage()
            );
        } finally {
            inFlightSessions.remove(activeSessionId);
        }
    }

    public SseEmitter streamChat(Long userId, String sessionId, String message) {
        // 前置同步校验与归属鉴权，确保无效请求直接返回 400/404/409/503 而非 200 SSE
        ChatContext context = prepareContext(userId, sessionId, message);
        String activeSessionId = context.session().getSessionId();
        acquireSessionSlot(activeSessionId);

        SseEmitter emitter = new SseEmitter(properties.getTimeout().plusSeconds(5).toMillis());
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicReference<Call> activeCall = new AtomicReference<>();

        Runnable cancelUpstream = () -> {
            cancelled.set(true);
            Call call = activeCall.get();
            if (call != null && !call.isCanceled()) {
                call.cancel();
            }
        };
        emitter.onTimeout(() -> {
            cancelUpstream.run();
            emitter.complete();
        });
        emitter.onCompletion(cancelUpstream);
        emitter.onError(ex -> cancelUpstream.run());

        try {
            streamExecutor.execute(() -> streamChatAsync(emitter, context, cancelled, activeCall));
        } catch (RuntimeException ex) {
            inFlightSessions.remove(activeSessionId);
            throw ex;
        }
        return emitter;
    }

    public Page<AiChatSession> listSessions(Long userId, long pageNum, long pageSize) {
        return sessionStore.findByUserId(validateUserId(userId), pageNum, pageSize);
    }

    public Page<AiChatMessage> listMessages(Long userId, String sessionId, long pageNum, long pageSize) {
        AiChatSession session = findOwnedSession(validateUserId(userId), normalizeSessionId(sessionId));
        return messageStore.findBySessionId(session.getSessionId(), pageNum, pageSize);
    }

    public AiChatSession renameSession(Long userId, String sessionId, String newTitle) {
        AiChatSession session = findOwnedSession(validateUserId(userId), normalizeSessionId(sessionId));
        String normalizedTitle = validateTitle(newTitle);
        session.setTitle(normalizedTitle);
        session.setUpdatedAt(clock.instant());
        sessionStore.update(session);
        return session;
    }

    public boolean deleteSession(Long userId, String sessionId) {
        Long validUserId = validateUserId(userId);
        String normalizedSessionId = normalizeSessionId(sessionId);
        AiChatSession session = findOwnedSession(validUserId, normalizedSessionId);
        if (inFlightSessions.contains(session.getSessionId())) {
            throw AiChatException.conflict("chat session has an in-progress request: " + normalizedSessionId);
        }
        return persistenceService.deleteSession(session.getSessionId(), validUserId);
    }

    private void streamChatAsync(
            SseEmitter emitter,
            ChatContext context,
            AtomicBoolean cancelled,
            AtomicReference<Call> activeCall
    ) {
        String activeSessionId = context.session().getSessionId();
        try {
            if (cancelled.get()) {
                return;
            }
            Instant userCreatedAt = clock.instant();
            sendEvent(emitter, "session", Map.of("sessionId", activeSessionId));
            DeepSeekChatClient.ChatResult result = deepSeekChatClient.streamChat(
                    context.messages(),
                    delta -> {
                        if (cancelled.get()) {
                            throw new DeepSeekChatClient.StreamCancelledException("SSE stream already cancelled");
                        }
                        sendEvent(emitter, "delta", Map.of("content", delta));
                    },
                    call -> {
                        activeCall.set(call);
                        if (cancelled.get()) {
                            call.cancel();
                        }
                    }
            );
            if (cancelled.get()) {
                return;
            }
            Instant assistantCreatedAt = clock.instant();
            persistenceService.persistCompletedRound(
                    context.session(),
                    context.newSession(),
                    context.userMessage(),
                    result,
                    properties.getModel(),
                    userCreatedAt,
                    assistantCreatedAt
            );
            sendEvent(emitter, "done", doneEventBody(result));
            emitter.complete();
        } catch (DeepSeekChatClient.StreamCancelledException ex) {
            log.debug("AI chat SSE stream cancelled/disconnected: sessionId={}", activeSessionId);
        } catch (AiChatException ex) {
            if (!cancelled.get()) {
                sendErrorAndComplete(emitter, ex.statusCode(), ex.getMessage());
            }
        } catch (Exception ex) {
            log.warn("Unexpected AI chat streaming failure: sessionId={}", activeSessionId, ex);
            if (!cancelled.get()) {
                sendErrorAndComplete(emitter, "upstream_error", "AI chat failed");
            }
        } finally {
            inFlightSessions.remove(activeSessionId);
        }
    }

    private ChatContext prepareContext(Long userId, String sessionId, String message) {
        if (!properties.hasApiKey()) {
            throw AiChatException.unavailable("DEEPSEEK_API_KEY is not configured");
        }
        Long validUserId = validateUserId(userId);
        String normalizedMessage = validateMessage(message);
        ResolvedSession resolved = resolveSession(validUserId, sessionId, normalizedMessage);

        List<GoldPriceSnapshot> recentSnapshots = goldPriceHistory.getRecent(properties.getRecentSnapshotLimit());
        BigDecimal activeThreshold = resolveActiveThreshold();
        List<GoldAlertHistory> recentAlerts = resolveRecentAlerts();

        List<DeepSeekChatClient.Message> messages = new ArrayList<>();
        messages.add(new DeepSeekChatClient.Message(
                "system",
                promptBuilder.buildSystemPrompt(recentSnapshots, activeThreshold, recentAlerts)
        ));
        if (!resolved.newSession()) {
            messages.addAll(historyMessages(resolved.session().getSessionId()));
        }
        messages.add(new DeepSeekChatClient.Message("user", normalizedMessage));
        return new ChatContext(resolved.session(), resolved.newSession(), normalizedMessage, List.copyOf(messages));
    }

    private ResolvedSession resolveSession(Long userId, String sessionId, String firstMessage) {
        String normalizedSessionId = normalizeOptionalSessionId(sessionId);
        if (normalizedSessionId != null) {
            return new ResolvedSession(findOwnedSession(userId, normalizedSessionId), false);
        }
        Instant now = clock.instant();
        AiChatSession session = new AiChatSession();
        session.setSessionId(UUID.randomUUID().toString().replace("-", ""));
        session.setUserId(userId);
        session.setTitle(toTitle(firstMessage));
        session.setCreatedAt(now);
        session.setUpdatedAt(now);
        // 新会话仅在首轮对话完成后随消息一起事务入库，避免上游失败产生空会话
        return new ResolvedSession(session, true);
    }

    private AiChatSession findOwnedSession(Long userId, String sessionId) {
        return sessionStore.findBySessionIdAndUserId(sessionId, userId)
                .orElseThrow(() -> AiChatException.notFound("chat session not found: " + sessionId));
    }

    private void acquireSessionSlot(String sessionId) {
        if (!inFlightSessions.add(sessionId)) {
            throw AiChatException.conflict("chat session already has an in-progress request: " + sessionId);
        }
    }

    private BigDecimal resolveActiveThreshold() {
        if (thresholdStore == null) {
            return null;
        }
        try {
            return thresholdStore.getThreshold().orElse(null);
        } catch (Exception ex) {
            log.debug("Failed to read active threshold for AI prompt", ex);
            return null;
        }
    }

    private List<GoldAlertHistory> resolveRecentAlerts() {
        if (alertHistoryStore == null) {
            return List.of();
        }
        try {
            return alertHistoryStore.findRecent(RECENT_ALERT_PROMPT_LIMIT);
        } catch (Exception ex) {
            log.debug("Failed to read recent alert history for AI prompt", ex);
            return List.of();
        }
    }

    private List<DeepSeekChatClient.Message> historyMessages(String sessionId) {
        List<AiChatMessage> recent = new ArrayList<>(
                messageStore.findRecentBySessionIdDesc(sessionId, properties.getMaxHistoryMessages())
        );
        recent.sort(Comparator.comparing(AiChatMessage::getCreatedAt)
                .thenComparing(AiChatMessage::getId, Comparator.nullsLast(Comparator.naturalOrder())));
        return recent.stream()
                .filter(message -> isChatRole(message.getRole()))
                .filter(message -> message.getContent() != null && !message.getContent().isBlank())
                .map(message -> new DeepSeekChatClient.Message(
                        message.getRole().trim().toLowerCase(Locale.ROOT),
                        message.getContent()
                ))
                .toList();
    }

    private Long validateUserId(Long userId) {
        if (userId == null || userId <= 0) {
            throw AiChatException.badRequest("authenticated userId is required");
        }
        return userId;
    }

    private String validateMessage(String message) {
        if (message == null) {
            throw AiChatException.badRequest("message must not be null");
        }
        String normalized = message.trim();
        if (normalized.isEmpty()) {
            throw AiChatException.badRequest("message must not be blank");
        }
        if (normalized.length() > properties.getMaxUserMessageLength()) {
            throw AiChatException.badRequest("message length must be <= " + properties.getMaxUserMessageLength());
        }
        return normalized;
    }

    private String validateTitle(String title) {
        if (title == null) {
            throw AiChatException.badRequest("title must not be null");
        }
        String normalized = title.replaceAll("\\s+", " ").trim();
        if (normalized.isEmpty()) {
            throw AiChatException.badRequest("title must not be blank");
        }
        if (normalized.length() > MAX_TITLE_LENGTH) {
            throw AiChatException.badRequest("title length must be <= " + MAX_TITLE_LENGTH);
        }
        return normalized;
    }

    private String normalizeSessionId(String sessionId) {
        String normalized = normalizeOptionalSessionId(sessionId);
        if (normalized == null) {
            throw AiChatException.badRequest("sessionId must not be blank");
        }
        return normalized;
    }

    private String normalizeOptionalSessionId(String sessionId) {
        if (sessionId == null) {
            return null;
        }
        String normalized = sessionId.trim();
        return normalized.isEmpty() ? null : normalized;
    }

    private String toTitle(String message) {
        String oneLine = message.replaceAll("\\s+", " ").trim();
        if (oneLine.length() <= 40) {
            return oneLine;
        }
        return oneLine.substring(0, 40);
    }

    private boolean isChatRole(String role) {
        if (role == null) {
            return false;
        }
        String normalized = role.trim().toLowerCase(Locale.ROOT);
        return "user".equals(normalized) || "assistant".equals(normalized);
    }

    private void sendEvent(SseEmitter emitter, String name, Object data) throws IOException {
        try {
            emitter.send(SseEmitter.event().name(name).data(data));
        } catch (IllegalStateException ex) {
            throw new IOException("SSE emitter is already completed", ex);
        }
    }

    private void sendErrorAndComplete(SseEmitter emitter, String status, String message) {
        try {
            sendEvent(emitter, "error", Map.of(
                    "status", status,
                    "message", message
            ));
            emitter.complete();
        } catch (Exception sendEx) {
            log.debug("Failed to send SSE error event", sendEx);
        }
    }

    private Map<String, Object> usageMap(DeepSeekChatClient.Usage usage) {
        if (usage == null) {
            return Map.of();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("promptTokens", usage.promptTokens());
        body.put("completionTokens", usage.completionTokens());
        body.put("totalTokens", usage.totalTokens());
        return body;
    }

    private Map<String, Object> doneEventBody(DeepSeekChatClient.ChatResult result) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", result.content());
        body.put("finishReason", result.finishReason());
        body.put("usage", usageMap(result.usage()));
        return body;
    }

    private record ResolvedSession(AiChatSession session, boolean newSession) {
    }

    private record ChatContext(
            AiChatSession session,
            boolean newSession,
            String userMessage,
            List<DeepSeekChatClient.Message> messages
    ) {
    }

    public record ChatResponse(
            String sessionId,
            String message,
            String finishReason,
            DeepSeekChatClient.Usage usage
    ) {
    }
}
