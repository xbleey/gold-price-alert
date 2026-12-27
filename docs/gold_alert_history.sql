-- 金价波动告警历史记录表（记录所有等级，含 P1/P2 及自定义等级）
CREATE TABLE IF NOT EXISTS `gold_alert_history` (
    `id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '主键',
    `alert_level` VARCHAR(16) NOT NULL COMMENT '告警等级：P1~P9999',
    `window_minutes` INT NOT NULL DEFAULT 0 COMMENT '触发观察窗口（分钟）',
    `alert_time_utc` DATETIME(6) NOT NULL COMMENT '告警时间（UTC）',
    `alert_time_beijing` DATETIME(6) NOT NULL COMMENT '告警时间（北京时间，UTC+8）',
    `threshold_percent` DECIMAL(10, 4) NOT NULL COMMENT '阈值（百分比）',
    `change_percent` DECIMAL(10, 4) NOT NULL COMMENT '变化值（百分比）',
    `baseline_price` DECIMAL(19, 6) NOT NULL COMMENT '报警前金价',
    `latest_price` DECIMAL(19, 6) NOT NULL COMMENT '报警当前金价',
    `created_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '记录创建时间（UTC）',
    KEY `idx_gold_alert_history_time_id` (`alert_time_utc`, `id`),
    KEY `idx_gold_alert_history_level_time` (`alert_level`, `alert_time_utc`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='金价波动告警历史';
