# Copilot Instructions for gold-price-alert-be

## Big Picture
- Java 21 + Spring Boot 4.1 (Jackson 3 `tools.jackson`) application that polls `XAU/USD` spot gold prices, persists snapshots in MySQL, evaluates volatility & fixed-threshold alerts, sends async email notifications, and provides DeepSeek AI chat backed by market context.
- Main runtime path: `GoldPriceFetcher.fetch()` (scheduled by `gold.fetch-interval`) and `FetchPriceController` (`POST /price/fetch`, legacy `GET /price`) call `fetchOnce()` under a fetch lock.
- Core flow: validate price (`> 0`) -> persist `gold_price_snapshot` (on price change) -> evaluate volatility alerts (`GoldAlertEvaluator`) -> persist `gold_alert_history` (with `window_minutes`) -> notify `GoldAlertEmailService` (async `mailExecutor`).
- Threshold flow runs in the same fetch cycle: `GoldThresholdAlertEvaluator` detects symmetric crossings (`UP >=`, `DOWN <=`) and `GoldThresholdAlertScheduler` schedules cancellable delayed reminders (0m/1m/3m/6m/10m).
- Alert level configs (`P1~P5` built-in defaults from `GoldAlertLevel`, plus `P6~P9999`) are persisted in Redis (`gold:alert:levels:config`) via `GoldAlertLevelConfigStore` with a short local cache and read-error protection.

## Code Boundaries
- `controller/`: HTTP endpoints + `GlobalExceptionHandler` + `ApiResponses` (no direct mapper access).
- `service/`: business rules (fetching, evaluation, async email notification, scheduling, API status monitoring, auth/session management, AI chat & `AiChatPersistenceService`).
- `repository/`: persistence operations wrapping MyBatis-Plus mappers.
- `mapper/`: thin `BaseMapper` interfaces; avoid business logic here.
- `model/`: DB-mapped entities (`@TableName/@TableField`) and API payload models.
- `web/`: `TraceIdFilter` (validated trace IDs), `RequestLoggingFilter` (redacted sensitive paths/fields), `BearerTokenAuthenticationFilter` (registered only inside `SecurityConfig`), `BearerTokenExtractor`.

## Data and State Conventions
- DB schema contracts live in `docs/*.sql`; production upgrades live in `docs/migrations/`.
- `AiChatSession` ownership is bound to `app_user.id` (`user_id`), never mutable `username`.
- `GoldThresholdStore` owns threshold lifecycle (`PENDING -> TRIGGERED/CLEARED`), Redis TTL cache `gold:alert:threshold`, and cancels pending reminders on clear/reset.
- `GoldPriceHistory.getRecent(n)` returns newest-first order (index `0` is latest, capped at `1000`), and read operations do not take the write lock.
- Time-dependent code must use injected `Clock`.
- Use Jackson 3 (`tools.jackson.databind.ObjectMapper`) consistently; do not re-introduce Jackson 2 `com.fasterxml.jackson.databind`.

## Critical Behavior to Preserve
- `GoldPriceFetcher` polls during global spot gold trading hours (Sunday 22:00 UTC through Friday 22:00 UTC) and skips global market closures (Jan 1, Good Friday, Dec 25).
- `GoldAlertEvaluator` skips stale baselines older than `max(window, gold.max-baseline-lag)` before target, and picks the candidate with largest absolute percent move (tie-breaker: higher `levelRank`).
- `GoldAlertEmailService` checks targets and cooldown before sending, only records cooldown after delivery succeeds, and never allows escalation to bypass a level's own active cooldown.
- `AdminAccountInitializer` bootstraps an admin account ONLY when `app_user` is completely empty (`count() == 0`).
- `SecurityConfig` permits `DispatcherType.ASYNC` and `DispatcherType.ERROR`, keeps `/users/**` restricted to `ADMIN`, and requires authentication for other non-public routes.
- `AppUserService` revokes all active Redis sessions when a user is deleted, disabled, renamed, or has password/role changed, and blocks deleting/disabling self or the last enabled `ADMIN`.

## Developer Workflows
- Run tests: `mvn test`
- Run app locally: `mvn spring-boot:run` (port `8080`)
- Build artifact: `mvn clean package` (`target/gold-price-alert-be.jar`)
- Build container: `docker build -t gold-price-alert-be .`
