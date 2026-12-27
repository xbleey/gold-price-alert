package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.model.AiChatMessage;
import com.xbleey.goldpricealert.model.AiChatSession;
import com.xbleey.goldpricealert.repository.AiChatMessageStore;
import com.xbleey.goldpricealert.repository.AiChatSessionStore;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

@Service
public class AiChatPersistenceService {

    private final AiChatSessionStore sessionStore;
    private final AiChatMessageStore messageStore;

    public AiChatPersistenceService(AiChatSessionStore sessionStore, AiChatMessageStore messageStore) {
        this.sessionStore = sessionStore;
        this.messageStore = messageStore;
    }

    @Transactional
    public void persistCompletedRound(
            AiChatSession session,
            boolean newSession,
            String userMessage,
            DeepSeekChatClient.ChatResult result,
            String model,
            Instant userCreatedAt,
            Instant assistantCreatedAt
    ) {
        if (newSession) {
            session.setUpdatedAt(assistantCreatedAt);
            sessionStore.save(session);
        }

        AiChatMessage user = new AiChatMessage();
        user.setSessionId(session.getSessionId());
        user.setRole("user");
        user.setContent(userMessage);
        user.setCreatedAt(userCreatedAt);
        messageStore.save(user);

        DeepSeekChatClient.Usage usage = result.usage();
        AiChatMessage assistant = new AiChatMessage();
        assistant.setSessionId(session.getSessionId());
        assistant.setRole("assistant");
        assistant.setContent(result.content());
        assistant.setModel(model);
        assistant.setFinishReason(result.finishReason());
        assistant.setPromptTokens(usage == null ? null : usage.promptTokens());
        assistant.setCompletionTokens(usage == null ? null : usage.completionTokens());
        assistant.setTotalTokens(usage == null ? null : usage.totalTokens());
        assistant.setCreatedAt(assistantCreatedAt);
        messageStore.save(assistant);

        if (!newSession) {
            session.setUpdatedAt(assistantCreatedAt);
            sessionStore.update(session);
        }
    }

    @Transactional
    public boolean deleteSession(String sessionId, Long userId) {
        messageStore.deleteBySessionId(sessionId);
        return sessionStore.deleteBySessionIdAndUserId(sessionId, userId) > 0;
    }
}
