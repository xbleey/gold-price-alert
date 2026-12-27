package com.xbleey.goldpricealert.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xbleey.goldpricealert.enums.AlertDirection;
import com.xbleey.goldpricealert.enums.GoldAlertLevel;
import com.xbleey.goldpricealert.model.GoldAlertHistory;
import com.xbleey.goldpricealert.repository.GoldAlertHistoryStore;
import com.xbleey.goldpricealert.service.GoldAlertLevelName;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/alert")
public class AlertController {

    private final GoldAlertHistoryStore alertHistoryStore;

    public AlertController(GoldAlertHistoryStore alertHistoryStore) {
        this.alertHistoryStore = alertHistoryStore;
    }

    @GetMapping("/list")
    public Map<String, Object> list(
            @RequestParam(name = "pageNum", defaultValue = "1") long pageNum,
            @RequestParam(name = "pageSize", defaultValue = "20") long pageSize,
            @RequestParam(name = "alertLevel", required = false) List<String> alertLevels,
            @RequestParam(name = "direction", required = false) List<String> directions
    ) {
        long safePageNum = Math.max(1L, pageNum);
        long safePageSize = Math.clamp(pageSize, 1L, 200L);

        List<String> normalizedAlertLevels = normalizeAlertLevels(alertLevels);
        List<AlertDirection> normalizedDirections = normalizeDirections(directions);
        AlertDirection directionFilter = normalizedDirections.size() == 1 ? normalizedDirections.getFirst() : null;

        Page<GoldAlertHistory> result = alertHistoryStore.findPage(
                safePageNum,
                safePageSize,
                normalizedAlertLevels,
                directionFilter
        );
        return Map.of(
                "current", result.getCurrent(),
                "pageSize", result.getSize(),
                "total", result.getTotal(),
                "pages", result.getPages(),
                "records", result.getRecords()
        );
    }

    private List<String> normalizeAlertLevels(List<String> alertLevels) {
        if (alertLevels == null || alertLevels.isEmpty()) {
            return List.of();
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String level : alertLevels) {
            if (level == null || level.isBlank()) {
                continue;
            }
            for (String part : level.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    normalized.add(resolveAlertLevel(trimmed));
                }
            }
        }
        return normalized.isEmpty() ? List.of() : List.copyOf(normalized);
    }

    private List<AlertDirection> normalizeDirections(List<String> directions) {
        if (directions == null || directions.isEmpty()) {
            return List.of();
        }
        Set<AlertDirection> normalized = new LinkedHashSet<>();
        for (String direction : directions) {
            if (direction == null || direction.isBlank()) {
                continue;
            }
            for (String part : direction.split(",")) {
                String trimmed = part.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                AlertDirection resolved = resolveDirection(trimmed);
                if (resolved == null) {
                    throw new IllegalArgumentException("invalid direction: " + trimmed);
                }
                normalized.add(resolved);
            }
        }
        return normalized.isEmpty() ? List.of() : List.copyOf(normalized);
    }

    private String resolveAlertLevel(String rawLevel) {
        String normalizedInput = rawLevel.trim();
        if (GoldAlertLevelName.isValid(normalizedInput)) {
            return GoldAlertLevelName.normalize(normalizedInput);
        }

        String upperInput = normalizedInput.toUpperCase(Locale.ROOT);
        for (GoldAlertLevel level : GoldAlertLevel.values()) {
            if (level.name().equals(upperInput)
                    || level.getLevelName().equalsIgnoreCase(normalizedInput)) {
                return level.getLevelName();
            }
        }

        throw new IllegalArgumentException("invalid alertLevel: " + rawLevel);
    }

    private AlertDirection resolveDirection(String rawDirection) {
        String upperInput = rawDirection.toUpperCase(Locale.ROOT);
        if ("UP".equals(upperInput)
                || "RISE".equals(upperInput)
                || "涨".equals(rawDirection)
                || "上涨".equals(rawDirection)
                || "上升".equals(rawDirection)) {
            return AlertDirection.UP;
        }
        if ("DOWN".equals(upperInput)
                || "FALL".equals(upperInput)
                || "跌".equals(rawDirection)
                || "下跌".equals(rawDirection)
                || "下降".equals(rawDirection)) {
            return AlertDirection.DOWN;
        }
        return null;
    }
}
