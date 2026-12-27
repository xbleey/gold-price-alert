-- 邮件收件人配置表（替代 GOLD_MAIL_RECIPIENTS 环境变量）
CREATE TABLE IF NOT EXISTS `gold_mail_recipient` (
    `id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '主键',
    `email` VARCHAR(320) NOT NULL COMMENT '收件人邮箱（唯一）',
    `enabled` TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否启用：1=启用，0=禁用',
    `created_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '创建时间（UTC）',
    `updated_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6) COMMENT '更新时间（UTC）',
    UNIQUE KEY `uk_gold_mail_recipient_email` (`email`),
    KEY `idx_gold_mail_recipient_enabled` (`enabled`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='告警邮件收件人配置';
