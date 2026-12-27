-- 系统用户表（Spring Security 认证）
CREATE TABLE IF NOT EXISTS `app_user` (
    `id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '主键',
    `username` VARCHAR(64) NOT NULL COMMENT '登录名（唯一）',
    `password` VARCHAR(255) NOT NULL COMMENT '密码（Spring Security 编码）',
    `role` VARCHAR(32) NOT NULL DEFAULT 'USER' COMMENT '角色：ADMIN/USER',
    `enabled` TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否启用：1=启用，0=禁用',
    `created_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '创建时间（UTC）',
    `updated_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6) COMMENT '更新时间（UTC）',
    UNIQUE KEY `uk_app_user_username` (`username`),
    KEY `idx_app_user_role_enabled` (`role`, `enabled`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='系统用户';

-- 仅当 app_user 表完全为空时，应用启动会自动初始化默认管理员账号（可通过环境变量 GOLD_INITIAL_ADMIN_USERNAME / GOLD_INITIAL_ADMIN_PASSWORD 配置）。
