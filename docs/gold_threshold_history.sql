-- 金价阈值触发历史记录表
CREATE TABLE IF NOT EXISTS `gold_threshold_history` (
    `id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '主键',
    `threshold` DECIMAL(19, 6) NOT NULL COMMENT '阈值',
    `set_at` DATETIME(6) NOT NULL COMMENT '阈值设置时间（UTC）',
    `triggered_at` DATETIME(6) NULL COMMENT '触发时间（UTC）',
    `triggered_price` DECIMAL(19, 6) NULL COMMENT '触发时金价',
    `status` VARCHAR(32) NOT NULL COMMENT '状态：PENDING/TRIGGERED/CLEARED',
    KEY `idx_gold_threshold_history_status_set_at` (`status`, `set_at`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='金价阈值触发历史';
