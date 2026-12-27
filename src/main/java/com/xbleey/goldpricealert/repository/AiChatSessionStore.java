package com.xbleey.goldpricealert.repository;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xbleey.goldpricealert.model.AiChatSession;

import java.util.Optional;

public interface AiChatSessionStore {

    AiChatSession save(AiChatSession session);

    int update(AiChatSession session);

    Optional<AiChatSession> findBySessionIdAndUserId(String sessionId, Long userId);

    Page<AiChatSession> findByUserId(Long userId, long pageNum, long pageSize);

    int deleteBySessionIdAndUserId(String sessionId, Long userId);
}
