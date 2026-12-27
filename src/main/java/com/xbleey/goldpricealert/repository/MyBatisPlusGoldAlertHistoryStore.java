package com.xbleey.goldpricealert.repository;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xbleey.goldpricealert.enums.AlertDirection;
import com.xbleey.goldpricealert.mapper.GoldAlertHistoryMapper;
import com.xbleey.goldpricealert.model.GoldAlertHistory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;

@Component
public class MyBatisPlusGoldAlertHistoryStore implements GoldAlertHistoryStore {

    private final GoldAlertHistoryMapper mapper;

    public MyBatisPlusGoldAlertHistoryStore(GoldAlertHistoryMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public GoldAlertHistory save(GoldAlertHistory record) {
        mapper.insert(record);
        return record;
    }

    @Override
    public Page<GoldAlertHistory> findPage(
            long pageNum,
            long pageSize,
            List<String> alertLevels,
            AlertDirection direction
    ) {
        long safePageNum = Math.max(1L, pageNum);
        long safePageSize = Math.clamp(pageSize, 1L, 200L);
        Page<GoldAlertHistory> page = Page.of(safePageNum, safePageSize);
        LambdaQueryWrapper<GoldAlertHistory> wrapper = new LambdaQueryWrapper<>();
        if (alertLevels != null && !alertLevels.isEmpty()) {
            wrapper.in(GoldAlertHistory::getAlertLevel, alertLevels);
        }
        if (direction == AlertDirection.UP) {
            wrapper.gt(GoldAlertHistory::getChangePercent, BigDecimal.ZERO);
        } else if (direction == AlertDirection.DOWN) {
            wrapper.lt(GoldAlertHistory::getChangePercent, BigDecimal.ZERO);
        }
        wrapper.orderByDesc(GoldAlertHistory::getAlertTimeUtc)
                .orderByDesc(GoldAlertHistory::getId);
        return mapper.selectPage(page, wrapper);
    }

    @Override
    public List<GoldAlertHistory> findRecent(int limit) {
        int safeLimit = Math.clamp(limit, 0, 200);
        if (safeLimit == 0) {
            return List.of();
        }
        LambdaQueryWrapper<GoldAlertHistory> wrapper = new LambdaQueryWrapper<>();
        wrapper.orderByDesc(GoldAlertHistory::getAlertTimeUtc)
                .orderByDesc(GoldAlertHistory::getId)
                .last("limit " + safeLimit);
        return List.copyOf(mapper.selectList(wrapper));
    }
}
