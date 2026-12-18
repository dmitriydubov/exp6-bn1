# Эксплуатация `subscription-billing`

Сводка конфигурации, таблиц реляционного хранилища и событий транзакционного аудита. Описание предметной модели и HTTP API приведено в [`README.md`](../README.md).

## Свойства конфигурации (`application.properties`)

| Свойство | Значение по умолчанию | Назначение |
|---|---|---|
| `spring.application.name` | `subscription-billing` | Имя сервиса в контексте Spring Boot |
| `spring.datasource.url` | `jdbc:h2:mem:billing;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1` | Встроенная БД H2 в режиме совместимости с PostgreSQL |
| `spring.datasource.driver-class-name` | `org.h2.Driver` | JDBC-драйвер хранилища |
| `spring.sql.init.mode` | `never` | Отключает `schema.sql`; версионная схема управляется миграциями Flyway (`classpath:db/migration`) |
| `billing.gateway.base-url` | `http://localhost:8099` | Базовый URL внешнего платёжного шлюза |
| `billing.gateway.connect-timeout` | `PT1S` | Таймаут установления HTTP-соединения со шлюзом |
| `billing.gateway.read-timeout` | `PT2S` | Таймаут ожидания HTTP-ответа шлюза |
| `billing.gateway.max-attempts` | `3` | Максимальное число попыток вызова шлюза на списание или возврат |
| `billing.gateway.initial-backoff` | `PT0.2S` | Пауза перед вторым вызовом шлюза (каждая следующая вдвое больше) |
| `billing.gateway.currency` | `USD` | Валюта списаний, передаваемая шлюзу |
| `billing.gateway.webhook-secret` | `${BILLING_GATEWAY_WEBHOOK_SECRET:local-dev-secret}` | Секрет HMAC-SHA256 для проверки вебхуков; в эксплуатации задаётся переменной окружения `BILLING_GATEWAY_WEBHOOK_SECRET` |
| `billing.gateway.signature-tolerance` | `PT5M` | Допустимое расхождение времени подписи `t` и часов сервиса (`Clock`) |
| `billing.payments.stuck-after` | `PT15M` | Возраст `PENDING`-платежа или возврата, после которого он попадает в сверку |
| `billing.payments.reconcile-interval` | `PT1M` | Период (и начальная задержка) фоновой сверки зависших операций |
| `billing.outbox.publish-interval` | `PT1S` | Период фоновой публикации неопубликованных событий `outbox_events` |

## Реляционная схема (миграции Flyway `src/main/resources/db/migration/V1__baseline.sql`, `V2__payments.sql`)

| Таблица | Ключи и ограничения | Назначение |
|---|---|---|
| `plans` | `PRIMARY KEY (code)` | Каталог тарифных планов (`MONTHLY` / `ANNUAL`, базовая ставка за место, квота за место, ставка перерасхода) |
| `accounts` | `PRIMARY KEY (id)`, `UNIQUE (external_ref)` | Организации-клиенты и их статус (`ACTIVE`, `SUSPENDED`) |
| `subscriptions` | `PRIMARY KEY (id)`, `FOREIGN KEY (account_id, plan_code)`, поле `version` | Подписки, границы текущего периода `[period_start, period_end)` и версия оптимистической блокировки |
| `usage_records` | `PRIMARY KEY (id)`, `UNIQUE (subscription_id, idempotency_key)` | События потребления ресурсов с защитой от дублей |
| `invoices` | `PRIMARY KEY (id)`, `FOREIGN KEY (subscription_id, account_id)` | Выставленные счета (`RECURRING`, `OVERAGE`) и их статус (`OPEN`, `PAID`, `VOID`) |
| `invoice_lines` | `PRIMARY KEY (id)`, `FOREIGN KEY (invoice_id) ON DELETE CASCADE` | Строки счёта в порядке `line_order` |
| `audit_events` | `PRIMARY KEY (id)`, `UNIQUE (seq)` | Журнал доменных событий, записываемый в одной транзакции с изменением состояния |
| `payments` | `PRIMARY KEY (id)`, `UNIQUE (seq)`, `FOREIGN KEY (invoice_id, account_id)`, `UNIQUE (invoice_id, idempotency_key)` | Платежи по счетам через внешний шлюз (`PENDING`, `SUCCEEDED`, `FAILED`, `PARTIALLY_REFUNDED`, `REFUNDED`) |
| `refunds` | `PRIMARY KEY (id)`, `UNIQUE (seq)`, `FOREIGN KEY (payment_id)`, `UNIQUE (payment_id, idempotency_key)` | Частичные и полные возвраты платежей (`PENDING`, `SUCCEEDED`, `FAILED`) |
| `outbox_events` | `PRIMARY KEY (id)`, `UNIQUE (seq)`, индекс `(published_at, seq)` | Транзакционный outbox для доставки событий другим сервисам в порядке `seq` |
| `payment_gateway_events` | `PRIMARY KEY (event_id)` | Реестр принятых подписанных событий вебхука шлюза для дедупликации |
| `flyway_schema_history` | служебная таблица Flyway | История применённых версионных миграций (`1` и `2`) |

## События outbox (`outbox_events`)

| `aggregate_type` | `event_type` | Поля JSON `payload` | Когда записывается |
|---|---|---|---|
| `INVOICE` | `INVOICE_PAID` | `invoiceId`, `accountId`, `subscriptionId`, `paymentId`, `amount`, `paidAt` | Переход платежа в `SUCCEEDED` и счёта в `PAID` (ответ шлюза, вебхук или сверка; не более одного раза на счёт) |
| `PAYMENT` | `PAYMENT_FAILED` | `paymentId`, `invoiceId`, `reason` | Переход платежа в `FAILED` (`DECLINED:...`, `GATEWAY_REJECTED:...`, `NOT_CHARGED`) |
| `PAYMENT` | `PAYMENT_REFUNDED` | `paymentId`, `refundId`, `amount`, `refundedTotal` | Переход возврата в `SUCCEEDED` (ответ шлюза или сверка) |

## События аудита

| `entity_type` | `event_type` | Когда записывается |
|---|---|---|
| `ACCOUNT` | `ACCOUNT_CREATED` | Создание организации |
| `ACCOUNT` | `ACCOUNT_SUSPENDED` | Перевод активной организации в `SUSPENDED` |
| `ACCOUNT` | `ACCOUNT_ACTIVATED` | Возврат приостановленной организации в `ACTIVE` |
| `SUBSCRIPTION` | `SUBSCRIPTION_CREATED` | Оформление новой подписки |
| `SUBSCRIPTION` | `SUBSCRIPTION_PAUSED` | Приостановка активной подписки |
| `SUBSCRIPTION` | `SUBSCRIPTION_RESUMED` | Возобновление приостановленной подписки |
| `SUBSCRIPTION` | `SUBSCRIPTION_CANCELED` | Отмена подписки |
| `SUBSCRIPTION` | `PERIOD_CLOSED` | Закрытие расчётного периода и переход к следующему |
| `INVOICE` | `INVOICE_ISSUED` | Выпуск счёта (`RECURRING` или `OVERAGE`) |
| `INVOICE` | `INVOICE_PAID` | Оплата открытого счёта (ручная или при успешном платеже через шлюз) |
| `INVOICE` | `INVOICE_VOIDED` | Аннулирование открытого счёта |
| `PAYMENT` | `PAYMENT_SUCCEEDED` | Успешное завершение платежа по счёту (`invoiceId`, `amount`, `chargeId`) |
| `PAYMENT` | `PAYMENT_REFUNDED` | Успешное завершение частичного или полного возврата платежа (`refundId`, `amount`, `refundedTotal`) |
