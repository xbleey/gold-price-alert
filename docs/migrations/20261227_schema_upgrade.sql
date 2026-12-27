-- ============================================================================
-- Schema Upgrade Migration Script (2026-12-27)
-- 适用于已有线上数据库从旧结构升级到最新版本。执行前请务必先备份数据库！
-- ============================================================================

-- 1. app_user: TIMESTAMP -> DATETIME(6)（消除 2038 年上限，统一时间精度）
ALTER TABLE `app_user`
    MODIFY COLUMN `created_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '创建时间（UTC）',
    MODIFY COLUMN `updated_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6) COMMENT '更新时间（UTC）';

-- 2. gold_mail_recipient: TIMESTAMP -> DATETIME(6)
ALTER TABLE `gold_mail_recipient`
    MODIFY COLUMN `created_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '创建时间（UTC）',
    MODIFY COLUMN `updated_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6) COMMENT '更新时间（UTC）';

-- 3. gold_price_snapshot: 清理非法空值/非正价格，约束 price NOT NULL，并优化 (fetched_at, id) 索引
DELETE FROM `gold_price_snapshot` WHERE `price` IS NULL OR `price` <= 0;

ALTER TABLE `gold_price_snapshot`
    MODIFY COLUMN `price` DECIMAL(19, 6) NOT NULL,
    ADD KEY `idx_gold_price_snapshot_fetched_at_id` (`fetched_at`, `id`);

-- 4. gold_alert_history: 放宽 alert_level、新增 window_minutes、统一时间类型与价格精度
ALTER TABLE `gold_alert_history`
    MODIFY COLUMN `alert_level` VARCHAR(16) NOT NULL COMMENT '告警等级：P1~P9999',
    ADD COLUMN `window_minutes` INT NOT NULL DEFAULT 0 COMMENT '触发观察窗口（分钟）' AFTER `alert_level`,
    MODIFY COLUMN `alert_time_utc` DATETIME(6) NOT NULL COMMENT '告警时间（UTC）',
    MODIFY COLUMN `alert_time_beijing` DATETIME(6) NOT NULL COMMENT '告警时间（北京时间，UTC+8）',
    MODIFY COLUMN `baseline_price` DECIMAL(19, 6) NOT NULL COMMENT '报警前金价',
    MODIFY COLUMN `latest_price` DECIMAL(19, 6) NOT NULL COMMENT '报警当前金价',
    MODIFY COLUMN `created_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '记录创建时间（UTC）',
    ADD KEY `idx_gold_alert_history_time_id` (`alert_time_utc`, `id`);

-- 5. gold_threshold_history: 统一时间类型与价格精度，优化排序索引
ALTER TABLE `gold_threshold_history`
    MODIFY COLUMN `threshold` DECIMAL(19, 6) NOT NULL COMMENT '阈值',
    MODIFY COLUMN `set_at` DATETIME(6) NOT NULL COMMENT '阈值设置时间（UTC）',
    MODIFY COLUMN `triggered_at` DATETIME(6) NULL COMMENT '触发时间（UTC）',
    MODIFY COLUMN `triggered_price` DECIMAL(19, 6) NULL COMMENT '触发时金价',
    DROP INDEX `idx_gold_threshold_history_status_set_at`,
    ADD KEY `idx_gold_threshold_history_status_set_at` (`status`, `set_at`, `id`);

-- 6. ai_chat_message: content 扩容为 MEDIUMTEXT，外键支持 ON DELETE CASCADE
ALTER TABLE `ai_chat_message`
    DROP FOREIGN KEY `fk_ai_chat_message_session`,
    MODIFY COLUMN `content` MEDIUMTEXT NOT NULL,
    ADD CONSTRAINT `fk_ai_chat_message_session`
        FOREIGN KEY (`session_id`) REFERENCES `ai_chat_session` (`session_id`) ON DELETE CASCADE;

-- 7. ai_chat_session: 从 username 绑定迁移为 user_id 外键绑定
ALTER TABLE `ai_chat_session`
    ADD COLUMN `user_id` BIGINT NULL AFTER `session_id`;

-- 7a. 根据已有 username 回填 app_user.id
UPDATE `ai_chat_session` s
    INNER JOIN `app_user` u ON LOWER(s.`username`) = LOWER(u.`username`)
SET s.`user_id` = u.`id`
WHERE s.`user_id` IS NULL;

-- 7b. 清理无法匹配到任何有效用户的孤立旧会话（因 fk_ai_chat_message_session 已启用 ON DELETE CASCADE，会级联删除对应消息）
-- 如需保留审计记录，请先手动备份后再执行以下 DELETE：
DELETE FROM `ai_chat_session` WHERE `user_id` IS NULL;

-- 7c. 收紧 user_id 为 NOT NULL、添加外键与索引，并移除旧 username 字段
ALTER TABLE `ai_chat_session`
    MODIFY COLUMN `user_id` BIGINT NOT NULL,
    DROP INDEX `idx_ai_chat_session_username_updated_at`,
    DROP COLUMN `username`,
    ADD KEY `idx_ai_chat_session_user_updated_at` (`user_id`, `updated_at`),
    ADD CONSTRAINT `fk_ai_chat_session_user` FOREIGN KEY (`user_id`) REFERENCES `app_user` (`id`);
