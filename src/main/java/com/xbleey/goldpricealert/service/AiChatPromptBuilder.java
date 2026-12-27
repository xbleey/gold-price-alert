package com.xbleey.goldpricealert.service;

import com.xbleey.goldpricealert.model.GoldAlertHistory;
import com.xbleey.goldpricealert.model.GoldPriceSnapshot;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.format.DateTimeFormatter;
import java.util.List;

@Component
public class AiChatPromptBuilder {

    public String buildSystemPrompt(List<GoldPriceSnapshot> recentSnapshots) {
        return buildSystemPrompt(recentSnapshots, null, List.of());
    }

    public String buildSystemPrompt(
            List<GoldPriceSnapshot> recentSnapshots,
            BigDecimal activeThreshold,
            List<GoldAlertHistory> recentAlerts
    ) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("""
                你是一个黄金市场中文对话助手，主要围绕 XAU/USD 黄金价格、波动、告警、风险和宏观影响因素回答问题。
                回答时优先使用系统提供的最近行情快照、告警记录和监控阈值，并明确引用数据时间。
                如果系统没有提供实时行情，必须说明当前系统暂无最新行情，不要编造实时价格。
                不承诺收益，不给保证性的买入或卖出结论；可以提供分析框架、风险提示和可验证的观察指标。
                """);

        prompt.append("\n系统提供的最近 XAU/USD 快照：\n");
        if (recentSnapshots == null || recentSnapshots.isEmpty()) {
            prompt.append("- 暂无最近行情快照。\n");
        } else {
            appendSnapshotSummary(prompt, recentSnapshots);
            for (GoldPriceSnapshot snapshot : recentSnapshots) {
                prompt.append("- fetchedAt=")
                        .append(formatInstant(snapshot))
                        .append(", price=")
                        .append(formatPrice(snapshot == null ? null : snapshot.getPrice()))
                        .append(", symbol=")
                        .append(blankToUnknown(snapshot == null ? null : snapshot.getSymbol()))
                        .append(", sourceUpdatedAt=")
                        .append(snapshot == null || snapshot.getUpdatedAt() == null
                                ? "unknown"
                                : DateTimeFormatter.ISO_INSTANT.format(snapshot.getUpdatedAt()))
                        .append("\n");
            }
        }

        prompt.append("\n当前监控阈值：\n");
        if (activeThreshold == null) {
            prompt.append("- 暂未设置价格提醒阈值。\n");
        } else {
            prompt.append("- activeThreshold=").append(activeThreshold.toPlainString()).append(" USD/oz\n");
        }

        prompt.append("\n最近触发的波动告警记录：\n");
        if (recentAlerts == null || recentAlerts.isEmpty()) {
            prompt.append("- 暂无最近波动告警记录。\n");
        } else {
            for (GoldAlertHistory alert : recentAlerts) {
                if (alert == null) {
                    continue;
                }
                prompt.append("- time=")
                        .append(alert.getAlertTimeUtc() == null
                                ? "unknown"
                                : DateTimeFormatter.ISO_INSTANT.format(alert.getAlertTimeUtc()))
                        .append(", level=").append(blankToUnknown(alert.getAlertLevel()))
                        .append(", windowMinutes=").append(alert.getWindowMinutes() == null ? "unknown" : alert.getWindowMinutes())
                        .append(", changePercent=").append(formatPercent(alert.getChangePercent())).append("%")
                        .append(", price=").append(formatPrice(alert.getBaselinePrice()))
                        .append(" -> ").append(formatPrice(alert.getLatestPrice()))
                        .append("\n");
            }
        }
        return prompt.toString();
    }

    private void appendSnapshotSummary(StringBuilder prompt, List<GoldPriceSnapshot> recentSnapshots) {
        BigDecimal min = null;
        BigDecimal max = null;
        for (GoldPriceSnapshot snapshot : recentSnapshots) {
            if (snapshot == null || snapshot.getPrice() == null) {
                continue;
            }
            BigDecimal price = snapshot.getPrice();
            if (min == null || price.compareTo(min) < 0) {
                min = price;
            }
            if (max == null || price.compareTo(max) > 0) {
                max = price;
            }
        }
        if (min != null && max != null && recentSnapshots.size() > 1) {
            prompt.append("- 区间概要（最近 ")
                    .append(recentSnapshots.size())
                    .append(" 条）：最高=")
                    .append(max.toPlainString())
                    .append(", 最低=")
                    .append(min.toPlainString())
                    .append("\n");
        }
    }

    private String formatInstant(GoldPriceSnapshot snapshot) {
        if (snapshot == null || snapshot.getFetchedAt() == null) {
            return "unknown";
        }
        return DateTimeFormatter.ISO_INSTANT.format(snapshot.getFetchedAt());
    }

    private String formatPrice(BigDecimal price) {
        return price == null ? "unknown" : price.toPlainString();
    }

    private String formatPercent(BigDecimal value) {
        return value == null ? "unknown" : value.setScale(4, RoundingMode.HALF_UP).toPlainString();
    }

    private String blankToUnknown(String value) {
        return value == null || value.isBlank() ? "unknown" : value.trim();
    }
}
