# obs-acquiring-service

Еквайринг банку: підключення компаній до приймання карток, оплати на сайті й у терміналі, повернення та виплати на рахунок. Еквайр — сам банк; картку приймає й гроші рухає його процесинг, а сервіс веде договори, стани, підписи та звірку.

Java 25, Spring Boot 4.0.11, PostgreSQL 18 (схема `acquiring`), gRPC з mTLS, TLS 1.3 з `X25519MLKEM768`. HTTP `8108`, gRPC `9108`.

**Номера картки тут немає.** Покупець вводить його на сторінці `obs-checkout-service` або процесингу банку. Сервіс приймає лише маску, схему, код авторизації, RRN і результат 3-D Secure; повний номер у звіті чи в тексті магазину відхиляється (`CARD_NUMBER_NOT_ALLOWED`).

## Підключення

`DRAFT → READY → SUBMITTED → ACTIVE ⇄ SUSPENDED → CLOSED`; також `CANCELLED` до відправлення та `REJECTED` від банку.

1. Компанія подає магазин: `channel` (`ONLINE` або `POS`), `name`, `mcc`, `siteUrl` чи `address`, `settlementAccountId`.
2. `ready` фіксує вміст разом з IBAN, `signing` відкриває підпис за матрицею, `submit` передає банку. Якщо IBAN або назва компанії за рахунком змінилися після підпису, сервіс повертає `SIGNED_CONDITIONS_CHANGED`.
3. Працівник банку призначає тариф і номер магазину в процесингу або відмовляє. Навіть нульовий тариф треба передати явно.
4. Компанія випускає ключ `obsm_…` для сервера свого сайту. Ключ показується один раз, зберігається лише хеш.

## Маршрути `/api/v1/acquiring`

| Дія | Метод | Право в Access |
|---|---|---|
| Магазини, історія, список ключів, термінали | `GET /merchants`, `/merchants/{id}`, `…/history`, `…/keys`, `/terminals` | `ACQUIRING_READ/READ` |
| Подати, змінити, провести заявку | `POST /merchants`, `PUT /merchants/{id}`, `POST …/ready`, `…/signing`, `…/submit`, `…/cancel` | `ACQUIRING_MANAGE/MANAGE` |
| Адреса й секрет сповіщень, ключі | `PUT …/callback`, `POST …/callback-secret`, `POST …/keys`, `DELETE …/keys/{keyId}` | `ACQUIRING_MANAGE/MANAGE` |
| Оплати, підсумки, CSV | `GET /payments?from&to&merchantId&state&pageToken&size`, `/payments/{id}`, `/payments/summary`, `/payments.csv` | `ACQUIRING_READ/READ` |
| Повернення | `GET /refunds`, `/refunds/{id}`, `…/history`, `/payments/{id}/refunds` | `ACQUIRING_READ/READ` |
| Створити й провести повернення | `POST /payments/{id}/refunds`, `/refunds/{id}/signing`, `…/submit`, `…/retry`, `…/cancel` | `ACQUIRING_REFUND/CREATE` |
| Виплати | `GET /settlements?from&to&merchantId&page&size`, `/settlements/{id}?afterItem&size` | `ACQUIRING_READ/READ` |

Зміни потребують `Idempotency-Key`, а кроки заявки й повернення ще й `{"expectedRevision": n}`. Суми — цілі числа в мінорних одиницях, дати — дні за Києвом.

## Для сайту магазину

`Authorization: Bearer obsm_…`, шлях `/api/merchant/v1/payments`:

- `POST` з `{orderId, amountMinor, currency, description, returnUrl}` повертає `checkoutUrl`, куди сайт веде покупця. Повтор із тим самим `orderId` повертає ту саму оплату; інша сума — `ORDER_ID_USED`.
- `GET /{paymentId}` — поточний стан.

**Збережені картки.** Додайте до оплати `customerId` — власний номер покупця в магазині. З `recurring: true` сторінка попросить дозвіл на подальші списання.

- `GET /api/merchant/v1/customers/{customerId}/cards` — маска, схема, строк (`YYMM`) і `chargeable`, чи дозволено списувати без покупця.
- `POST /payments` із `customerId` та `savedCardId` — списання без покупця: `checkoutUrl` немає, результат приходить сповіщенням. Без дозволу — `CARD_NOT_CHARGEABLE`.
- `DELETE /api/merchant/v1/customers/{customerId}/cards/{cardId}` — видалити. Магазин має дати покупцеві цю можливість.

Сповіщення надсилаються на `callback` принаймні один раз і в будь-якому порядку, тому магазин відсіює повтори за `eventId`. Заголовок — `OBS-Signature: t=<unix>,v1=<hex>`, де `v1` — HMAC-SHA256 із секретом сповіщень від рядка `<t>.<тіло>`. Повернення покупця на `returnUrl` оплату не підтверджує.

Сервіс дзвонить лише на публічні адреси за HTTPS і не йде за переадресаціями.

## Правила

- **Стан оплати** змінює лише звіт процесингу з більшою `version`. Та сама версія з іншим вмістом відхиляється. Оплата, підтверджена після закінчення строку, стає `PAID`. Міграція `V2` додає відбиток останнього звіту. До першої нової версії для старих оплат звіряються наявні в базі реквізити.
- **Повернення** разом не перевищують оплату: під блокуванням рахуються й ще не виконані. Якщо відповідь процесингу втрачено, перед кожною новою спробою сервіс питає `LookupRefund`. Без доказу повернення стає `OUTCOME_UNKNOWN`: сума лишається зайнятою, нічого не надсилається, запитання повторюються, а `retry` лише прискорює їх. Перед відправленням сервіс повторно перевіряє стан оплати й зарезервовану суму. Якщо банк уже скасував оплату або повернув частину коштів і ліміт перевищено, відправлення зупиняється. Якщо попередня спроба могла дійти до банку, резерв залишається, доки процесинг не доведе, що її не отримав. Після цього повернення можна надіслати ще раз або скасувати й звільнити суму.
- **Виплата** звіряється двічі: `discrepancies` порівнює її підсумки зі складом, `credit` — із зарахуванням на рахунок (`EXPECTED`, `OVERDUE`, `CREDITED`, `MISMATCH`, `NOTHING_DUE`). Проводка береться з `obs.payment.account-operations.v1` за рахунком і `posting_reference`. Ідентифікатор виплати належить одному магазину. Повернення іншого магазину залишаються непідтвердженими, навіть коли обидва магазини належать одній компанії.

## Банк

Контракт — [`acquiring.proto`](api/src/main/proto/obs/acquiring/v1/acquiring.proto).

- `AcquiringProcessor` реалізує `obs-checkout-service` або власний процесинг банку: `OpenCheckout` повертає сторінку оплати, `SubmitRefund` приймає повернення, `LookupRefund` каже, що з ним сталося. Лише `NOT_ACCEPTED` дозволяє надіслати знову, тож його можна повертати тільки з гарантією, що запізнілий запит не буде виконано; коли запису немає — `UNKNOWN`. `payment_id` і `refund_id` — постійні ключі від дублів. Без адреси процесингу оплати не створюються, а повернення чекають у черзі.
- `SavedCardProcessor` — збережені картки; процесинг без них його не реалізує.
- `AcquiringEventService` приймає звіти про оплати, повернення, термінали й виплати. `ABORTED` — звіт прийшов зарано, повторіть пізніше. З `content_hash` звіт про повернення приймається, навіть якщо відповідь на відправлення втрачено.
- `AcquiringReviewService` — рішення банку, викликає `obs-backoffice-service`.

## Налаштування

| Змінна | Значення |
|---|---|
| `ACQUIRING_DB_URL`, `_DB_USERNAME`, `_DB_PASSWORD` | PostgreSQL |
| `ACQUIRING_TLS_CERTIFICATE`, `_TLS_PRIVATE_KEY`, `_TLS_CA` | gRPC-сервер |
| `ACQUIRING_AUTH_ADDRESS`, `_ACCESS_ADDRESS`, `_ACCOUNT_ADDRESS`, `_ESIGN_ADDRESS` | сусідні сервіси |
| `ACQUIRING_DEPENDENCY_TLS_CERTIFICATE`, `_PRIVATE_KEY`, `_CA` | клієнтський сертифікат, identity `acquiring` |
| `ACQUIRING_EVIDENCE_TLS_CERTIFICATE`, `_PRIVATE_KEY` | identity `acquiring-evidence` для читання доказів |
| `ACQUIRING_BANK_ADDRESS`, `ACQUIRING_BANK_TLS_CERTIFICATE`, `_PRIVATE_KEY`, `_CA` | процесинг: або все, або нічого |
| `ACQUIRING_BANK_CONNECTORS`, `ACQUIRING_BACKOFFICE` | SPIFFE identity процесингу й бек-офісу; порожньо — нікому |
| `ACQUIRING_SECRET_KEY` | 32 байти в Base64, шифрує секрети сповіщень |
| `ACQUIRING_KAFKA_BOOTSTRAP_SERVERS`, `_KAFKA_SECURITY_PROTOCOL` | аудит і проводки. За замовчуванням `SSL` із сертифікатом сервісу; відкритий брокер лише з профілем `dev`, `test` або `local` |
| `ACQUIRING_SIGNING_TIME`, `_DISPATCH_ATTEMPTS`, `_DISPATCH_RETRY`, `_NOTIFY_ATTEMPTS`, `_DISPATCH_RECONCILE_DELAY` | `PT23H`, `8`, `PT5S`, `20`, `PT15M` (як часто питати про невідомий результат) |
| `ACQUIRING_TEST_SIGNING_ENABLED`, `ACQUIRING_CALLBACKS_ALLOW_PRIVATE` | лише профілі `dev`/`test` |

У сусідів: identity `acquiring` додайте до читачів Auth, Access і Account та до `ESIGN_DOCUMENT_OWNERS`; `acquiring-evidence` — до `ESIGN_EVIDENCE_READERS`. Gateway — `GATEWAY_ACQUIRING_URI`, бек-офіс — `BACKOFFICE_ACQUIRING_ENDPOINT`.

Сервер магазину має підтримувати `X25519MLKEM768`, якщо gateway приймає лише його; інакше банку потрібен окремий вхід для магазинів.

## Перевірка

`scripts/verify.sh` встановлює сусідні контракти й запускає всі тести; потрібні JDK 25.0.5+ і Docker.
