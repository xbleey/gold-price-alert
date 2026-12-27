package com.xbleey.goldpricealert.repository;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xbleey.goldpricealert.enums.AlertDirection;
import com.xbleey.goldpricealert.model.GoldAlertHistory;

import java.util.List;

public interface GoldAlertHistoryStore {

    GoldAlertHistory save(GoldAlertHistory record);

    default Page<GoldAlertHistory> findPage(
            long pageNum,
            long pageSize,
            List<String> alertLevels,
            AlertDirection direction
    ) {
        return Page.of(Math.max(1L, pageNum), Math.clamp(pageSize, 1L, 200L));
    }

    default List<GoldAlertHistory> findRecent(int limit) {
        return List.of();
    }

    static GoldAlertHistoryStore noop() {
        return record -> record;
    }
}
