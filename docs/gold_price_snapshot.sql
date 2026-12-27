CREATE TABLE IF NOT EXISTS `gold_price_snapshot` (
    `id` BIGINT NOT NULL AUTO_INCREMENT,
    `fetched_at` DATETIME(6) NOT NULL,
    `name` VARCHAR(64) DEFAULT NULL,
    `price` DECIMAL(19, 6) NOT NULL,
    `symbol` VARCHAR(16) DEFAULT NULL,
    `updated_at` DATETIME(6) DEFAULT NULL,
    `updated_at_readable` VARCHAR(64) DEFAULT NULL,
    PRIMARY KEY (`id`),
    KEY `idx_gold_price_snapshot_fetched_at_id` (`fetched_at`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='金价快照历史';
