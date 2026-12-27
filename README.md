# gold-price-alert-be

一个基于 Spring Boot 4 + Java 21 的金价监控与 AI 对话服务，定时拉取 `XAU/USD` 实时金价，按波动幅度与固定阈值触发告警邮件，并提供结合行情上下文的 DeepSeek AI 对话能力。

## 核心流程
1. 在现货黄金交易窗口（周日 22:00 UTC ~ 周五 22:00 UTC，跳过元旦、耶稣受难日、圣诞节）内，按 `gold.fetch-interval` 拉取最新价格；校验 `price > 0` 且仅在价格变化时入库（MySQL，并按 `gold.snapshot-retention-days` 定期清理过期快照）。
2. 对每个告警等级，取“该等级窗口对应时间点”之前的最近快照作为基准价（同时限制基准价最大陈旧度 `gold.max-baseline-lag`，避免休市/故障恢复后跨天误报）。
3. 计算涨跌幅（百分比），取绝对值与阈值比较；多个等级同时满足时按“绝对涨跌幅最大、平局取更高等级”选出本次告警并持久化到 `gold_alert_history`（含 `window_minutes`）。
4. 邮件通过独立异步线程池逐收件人发送，受 `min-level` 与 Redis 中 per-level 冷却时间控制：发送成功后才记录冷却，且同等级冷却优先受保护，跨级升级仅跳过其他等级限制。
5. 固定价格阈值支持对称上穿（`>=`）与下穿（`<=`）触发，并支持清空/重设阈值时自动取消待发延迟提醒邮件。

## 健康探针接口
- `GET /health/live`：存活探针，返回 `200` + `status=UP`。
- `GET /health/ready`：就绪探针，检查数据库与 Redis 连通性（不对外暴露底层异常细节，组件缺失或不可用返回 `503` + `status=DOWN`）。
- `GET /health`：等价于 `GET /health/ready`。

## API 认证（Spring Security + Redis 会话）
- `POST /auth/login`：JSON（`username`、`password`），支持防爆破失败限流，成功后返回 256-bit `accessToken`（Bearer Token）。
- `GET /auth/me`：返回当前登录态（请求头：`Authorization: Bearer <accessToken>`，RFC 6750 大小写不敏感）。
- `POST /auth/logout`：登出并撤销当前 Token（幂等）。
- 除 `/auth/login`、`/auth/logout`、`/health/**` 外，其余 API 均要求携带 Bearer Token；`/users/**` 仅 `ADMIN` 角色可访问。
- 用户被禁用、删除、改密、改角色或改用户名时，系统会自动吊销该用户在 Redis 中的全部历史会话。
- **默认管理员初始化**：仅当 `app_user` 表完全为空时，启动会自动创建初始管理员（默认 `admin/admin`，建议通过环境变量 `GOLD_INITIAL_ADMIN_USERNAME`、`GOLD_INITIAL_ADMIN_PASSWORD` 配置，删除或重命名 `admin` 后重启不会自动重建）。

## 告警等级配置（Redis 持久化）
告警等级与冷却配置统一持久化在 Redis（key: `gold:alert:levels:config`），不再从 `application.yml` 读取各等级窗口或冷却时间。
- 首次读取若 Redis 无数据，会用 `GoldAlertLevel` 内置 `P1~P5` 默认值初始化并写回 Redis；若 Redis 读取异常则回退内存缓存/默认值且绝不覆盖 Redis。
- `P1~P5` 为固定内置等级，允许修改 `window`、`thresholdPercent`、`cooldown`，禁止删除；支持新增/修改/删除 `P6~P9999`。
- 校验规则：`thresholdPercent` 必须 `> 0` 且 `<= 10`（最多两位小数），`window` 必须为正整数（分钟），`cooldown` 必须为非负整数（分钟）。

| 等级 | 默认观察窗口 | 默认触发阈值（绝对涨跌幅） | 默认冷却时间 |
| --- | --- | --- | --- |
| P1 (`INFO_LEVEL`) | 1 分钟 | 0.10% | 30 分钟 |
| P2 (`MINOR_LEVEL`) | 5 分钟 | 0.30% | 15 分钟 |
| P3 (`MODERATE_LEVEL`) | 15 分钟 | 0.60% | 10 分钟 |
| P4 (`MAJOR_LEVEL`) | 60 分钟 | 1.00% | 5 分钟 |
| P5 (`CRITICAL_LEVEL`) | 60 分钟 | 2.00% | 0 分钟 |

接口：
- `GET /alert/levels` / `GET /alert/levels/{levelName}`
- `POST /alert/levels` / `PUT /alert/levels/{levelName}` / `DELETE /alert/levels/{levelName}`
- `GET /alert/list?pageNum=1&pageSize=20&alertLevel=P3&direction=UP`（非法 `alertLevel` 或 `direction` 返回 `400`）

## 行情、阈值与测试接口
- `POST /price/fetch`（兼容 `GET /price`）：手动触发一次拉取与评估；失败返回 `503`。
- `GET /history?length=100`：查询最近快照（`length` 需 `> 0`，最大截断为 `1000`）。
- `GET /threshold` / `POST /threshold?value=3000`（要求 `value > 0`） / `DELETE /threshold`（清空并取消待发延迟提醒）。
- `POST /test/email`：基于最近 60 条快照发送测试告警邮件并返回结构化 JSON。

## AI 对话接口（DeepSeek）
会话按 `app_user.id`（`user_id`）隔离归属，提示词自动注入近期快照概要、当前阈值与最近告警记录：
- `POST /ai/chat`：JSON（`sessionId` 可选、`message`、`stream` 可选 `true/false`）。
  - 流式模式前置完成参数/权限校验，支持客户端断开自动取消上游请求，首轮对话完成后原子事务入库（避免空会话残留）。
- `GET /ai/chat/sessions?pageNum=1&pageSize=20`：分页查询当前用户的会话列表。
- `PUT /ai/chat/sessions/{sessionId}`：重命名会话标题（JSON：`title`）。
- `DELETE /ai/chat/sessions/{sessionId}`：删除会话及关联消息。
- `GET /ai/chat/sessions/{sessionId}/messages?pageNum=1&pageSize=50`：分页查询会话消息。

## 邮件收件人与用户管理（MySQL 持久化）
- 收件人：`GET|POST /mail/recipients`、`GET|PUT|DELETE /mail/recipients/{id}`。
- 用户管理（仅 `ADMIN`）：`GET|POST /users`、`GET|PUT|DELETE /users/{id}`（密码最少 8 位，禁止删除/禁用自身或最后一个启用中的管理员）。

## 数据库初始化与升级迁移
- 全新环境建表脚本位于 `docs/*.sql`。
- 已有旧版本数据库升级请先备份后执行迁移脚本：`docs/migrations/20261227_schema_upgrade.sql`（包含 `ai_chat_session.user_id` 回填与外键切换、`gold_alert_history.window_minutes` 新增、`TIMESTAMP -> DATETIME(6)` 与价格精度统一等）。

## 核心配置（`src/main/resources/application.yml`）
```yaml
gold:
  api-url: ${GOLD_API_URL:https://api.gold-api.com/price/XAU/USD}
  fetch-interval: ${GOLD_FETCH_INTERVAL:60s}
  max-baseline-lag: ${GOLD_MAX_BASELINE_LAG:15m}
  api-error-notify-interval: ${GOLD_API_ERROR_NOTIFY_INTERVAL:10m}
  snapshot-retention-days: ${GOLD_SNAPSHOT_RETENTION_DAYS:90}
  log-dir: ${GOLD_LOG_DIR:/app/logs}
  auth:
    session-ttl: ${GOLD_AUTH_SESSION_TTL:1h}
    initial-admin-username: ${GOLD_INITIAL_ADMIN_USERNAME:admin}
    initial-admin-password: ${GOLD_INITIAL_ADMIN_PASSWORD:admin}
    login-max-failures: ${GOLD_AUTH_LOGIN_MAX_FAILURES:10}
    login-lock-window: ${GOLD_AUTH_LOGIN_LOCK_WINDOW:5m}
  alert:
    mail:
      sender: ${GOLD_MAIL_SENDER:}
      min-level: ${GOLD_MAIL_MIN_LEVEL:MODERATE_LEVEL}
```

## 构建与运行
- 运行测试：`mvn test`
- 打包：`mvn clean package`（产出固定文件名 `target/gold-price-alert-be.jar`）
- 容器构建：`docker build -t gold-price-alert-be .`（非 root 用户运行，内置 `/health/live` 健康检查）
