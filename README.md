# TMS за BlueServ

Собствен Terminal Management System за терминалите с BlueServ: база данни, POS API за терминалите,
Web администрация и сървър за файлове. Заданието е в
[Claude Docs](https://claude.ai/artifact/NkMrwwhXaew1VXL96o43R4).

POS API-то следва договора **TMS POS API V1.5** без промяна. BlueServ 17.x работи с този сървър
само със смяна на адреса в TMS Settings (`tms.datecs.local:443`, път `/sxtms/online/tms/v2`).

## Състояние

| Етап | Съдържание | Статус |
|---|---|---|
| 1 – Ядро и POS API | сървър, база, миграции; serverstatus, registration, checkVer, saveHB, upResult, zenData, сваляне; въвеждане през скрипт | **в работа** – кодът и тестовете на договора са тук; чака сверка с V1.5 и проверка с терминал |
| 2 – Web и файлове | вход с TOTP, роли, мърчанти, терминали, профили, файлове, кампании, одит | **стъпки 1–2 готови**: вход + TOTP, 5 роли с организации, потребители, одит лог, списък и страница на терминал (блокиране, временна парола за App Lock); мърчанти и локации (нов, редакция, свързване/разкачане на терминали), процесорни профили (нов, редакция на полетата, копие; общи шаблони – само Администратор). Следва: създаване/редакция на терминал и тайни, CSV импорт, файлове, кампании, табло |
| 3 – Мониторинг, блокиране, RKL | табло, офлайн, TSY/UAY, RKL от Web | POS частта (TSY/UAY/autoRkl) е готова |
| 4 – Екстри | App Lock, известия, публично API, Grafana, WAL архив | App Lock е готов по [docs/tms-app-lock-backend-spec.md](docs/tms-app-lock-backend-spec.md) (draft 2): appLock в checkVer, `POST v2/{sn}/appLock`, appLockVersion/appLockEvents в saveHB, бутон „Issue temporary password“ в Web. BlueServ го включва след V1.6 |

Форматите, които не са описани в заданието, са предположения. Списъкът е в
[docs/pos-api-assumptions.md](docs/pos-api-assumptions.md).

## Структура

```
backend/                     Kotlin + Spring Boot 3.5, Java 21
  src/main/kotlin/bg/datecs/tms/
    pos/        POS API: контролер, checkVer, heartbeat, upResult, registration, zenData, филтър (Authorization, rate limit)
    terminal/   терминал + мърчант + профил с една заявка, версии, тайни
    update/     файлове (MD5/SHA-256, неизменяеми), кампании, кое да се предложи, токени за сваляне
    rkl/        RKL заявки и отчети
    heartbeat/  запис на heartbeat, месечни дялове (90 дни)
    crypto/     AES-256-GCM за тайните
    seed/       въвеждане от JSON (Етап 1)
    applock/    App Lock: PBKDF2, appLock в POS API, временна парола
    web/        Web API: вход (Argon2id + TOTP, сесия + CSRF), роли и права, потребители, терминали, одит
    audit/      запис в одит лога
    local/      профил local: вграден PostgreSQL + демо данни
  src/main/resources/db/migration/   Flyway (PostgreSQL 16)
  src/test/                          тестове на договора и на Web API (истински PostgreSQL, без Docker)
web/          React + TypeScript (Vite) – Web администрацията (английски, текстове в src/i18n.ts)
deploy/       Caddyfile, backup.sh
seed/         example.json – образец за въвеждане
docker-compose.yml
```

## Разработка (Windows / Linux)

Нужен е само JDK (Gradle сваля JDK 21 сам). Тестовете стартират вграден PostgreSQL 16, без Docker.

```bash
./gradlew :backend:test        # всички тестове, вкл. договора
./gradlew :backend:bootJar     # backend/build/libs/tms.jar
```

Локално пускане срещу PostgreSQL на `localhost:5432` (база/потребител/парола `tms`):

```bash
TMS_MASTER_KEY=$(openssl rand -base64 32) java -jar backend/build/libs/tms.jar --spring.profiles.active=dev
```

Профилът `dev` логва заявките на терминалите пълно. От тези логове се правят реалните заявки за тестовете на договора
(`backend/src/test/resources/contract/`).

### Локален тестов портал (Web) – без Docker и без PostgreSQL

Нужни са JDK (или Gradle сам сваля JDK 21) и Node.js 20+. Два терминала:

```bash
# 1) backend с вграден PostgreSQL (данните са в backend/data/pg и остават между пусканията)
./gradlew :backend:bootRun --args=--spring.profiles.active=local

# 2) Web
cd web && npm install && npm run dev      # http://localhost:5173
```

При първо пускане се създават демо организации (Datecs, Demo Distributor), 62 терминала с heartbeat и
по един потребител за всяка роля. Паролата на всички е `Demo-Pass-2026`:

| Потребител | Роля | Организация | TOTP |
|---|---|---|---|
| `admin` | Администратор | Datecs | QR код при първи вход |
| `fileop` | Оператор на файлове | Datecs | – |
| `support` | Поддръжка | Datecs | QR код при първи вход |
| `dist.manager` | Мениджър на мърчанти | Demo Distributor | – |
| `dist.support` | Поддръжка | Demo Distributor | QR код при първи вход |
| `viewer` | Наблюдател | Demo Distributor | – |

За TOTP: Google Authenticator, Microsoft Authenticator или друго TOTP приложение. Нов телефон → Administration →
Reset 2FA. Чиста демо база: спри backend-а и изтрий `backend/data/pg`.

Правилата за вход (заданието, „Сигурност“): Argon2id, задължителен TOTP за Администратор и Поддръжка, заключване за
15 минути след 5 грешни опита, изход след 30 минути без активност, смяна на паролата при първи вход.
Правата се проверяват в backend-а при всяка заявка; потребителят вижда само своята организация, освен Администратор.

## Пускане със Docker Compose (Ubuntu Server 24.04)

```bash
openssl rand -base64 32 > secrets/tms_master_key   # пази копие извън сървъра!
openssl rand -base64 24 > secrets/db_password
cat > .env <<EOF
TMS_HOST=tms.datecs.local
TMS_IP=192.168.1.50
TMS_POS_AUTHORIZATION=<статичната стойност, която BlueServ праща>
TMS_BACKUP_DIR=/mnt/nas/tms-backups
EOF
(cd web && npm ci && npm run build)                 # Web → web/dist, Caddy го сервира
docker compose up -d --build
```

Контейнери: `caddy` (единственият с отворен порт 443), `backend`, `db` (PostgreSQL 16), `backup` (нощен dump + копие на файловете).

Първият администратор (еднократно). Паролата се сменя при първия вход, а TOTP се настройва с QR код:

```bash
docker compose run --rm -e TMS_ADMIN_PASSWORD='<начална парола, 10+ знака>' backend --tms.bootstrap-admin=admin
```

Web: `https://tms.datecs.local/`. Останалите потребители се създават от Administration.

### Въвеждане на терминали и файлове (Етап 1)

Копирай `seed/example.json` като `seed/office.json`, попълни SN, TID и тайните и пусни:

```bash
docker compose run --rm backend --tms.seed.file=/seed/office.json
```

Повторното пускане обновява записите. Файловете (`files`) се посочват с път спрямо seed файла. Кампаниите (`campaigns`)
имат `target` като `{"sns":["..."]}`, `{"all":true}`, `{"models":["DX8000"]}`, `{"processors":["TSYS"]}`.
За RKL: SN-ите в `rkl`.

Тайните (`TSYS_AUTH_CODE`, `TSYS_FACTOR1/2`, `FISERV_DID`, `TSYS_GENKEY`) се записват криптирани с AES-256-GCM.
Seed файл с истински тайни не се комитва (`seed/*` е в `.gitignore`, освен примера).

### Настройка на терминала

BlueServ → TMS Settings: адрес `tms.datecs.local:443` (или IP-то от `TMS_IP`), път `/sxtms/online/tms/v2`.
Терминалът приема самоподписания сертификат. За браузърите се инсталира root сертификатът на Caddy:
`docker compose cp caddy:/data/caddy/pki/authorities/local/root.crt .`

## Сигурност – ограничения

- BlueServ приема всеки сертификат и праща статичен `Authorization`. На локален сървър това е приемливо.
  Преди публичен сървър BlueServ трябва да проверява сертификата (pinning), а всеки терминал – да получи собствен токен.
- Rate limit: 60 заявки/мин на SN и 600/мин на IP (`tms.pos.rate-limit-*`).
- Продукционният профил не логва телата на заявките.
