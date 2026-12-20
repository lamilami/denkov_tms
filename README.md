# Denkov TMS – Terminal Management System за BlueServ

Denkov TMS управлява платежните терминали с приложението BlueServ: кой терминал на кой мърчант е, с какви процесорни
настройки работи, какви версии има, кога е бил онлайн, кои обновявания да получи и кой може да го блокира или да
издаде временна парола. Състои се от база данни, POS API за терминалите, Web портал за хората и сървър за файлове.
Заданието е в [Claude Docs](https://claude.ai/artifact/NkMrwwhXaew1VXL96o43R4).

POS API-то следва договора **TMS POS API V1.5** без промяна. BlueServ 17.x работи с този сървър само със смяна на
адреса в TMS Settings (`tms.datecs.local:443`, път `/sxtms/online/tms/v2`).

## Как работи

```
 Терминали (BlueServ)                       Хора (браузър)
   checkVer, saveHB, upResult,                Web портал: вход + TOTP,
   appLock, сваляне на файлове                терминали, мърчанти, профили, одит
            │  HTTPS :443                              │  HTTPS :443
            └──────────────────┐        ┌──────────────┘
                         ┌─────▼────────▼─────┐
                         │       Caddy        │  TLS, единственият отворен порт
                         │ /sxtms/* /api/* → backend; останалото → web/dist
                         └─────────┬──────────┘
                         ┌─────────▼──────────┐
                         │  backend (Kotlin,  │  POS API + Web API + файлове
                         │  Spring Boot)      │  тайните: AES-256-GCM с главен ключ
                         └───┬───────────┬────┘
                 ┌───────────▼──┐   ┌────▼─────────────┐
                 │ PostgreSQL 16│   │ файлове (APK, FR,│
                 │  (само вътре)│   │ EMV) – volume    │
                 └───────┬──────┘   └────┬─────────────┘
                         └──────┬────────┘
                         ┌──────▼──────┐
                         │   backup    │  нощен dump + копие на файловете → NAS
                         └─────────────┘
```

- **Терминалът** пита периодично (checkVer) за конфигурация, обновявания, RKL и App Lock и праща heartbeat.
  TMS отговаря само на регистриран сериен номер (SN).
- **Конфигурацията** на терминала се сглобява от процесорния профил (общите полета), собствените му стойности и
  разшифрованите му тайни. Мърчантът и локацията дават данните за бона.
- **Хората** работят през Web портала според ролята си. Всяка промяна отива в одит лога.

## Технологии

| Част | Технология | Защо |
|---|---|---|
| Backend | Kotlin 2.2, Spring Boot 3.5, Java 21 | Екипът пише Kotlin (BlueServ); зрял и поддържан стек |
| База | PostgreSQL 16, миграции с Flyway | JSONB за процесорните полета, месечни дялове за heartbeat, без ръчни промени по схемата |
| Сигурност | Spring Security 6, Argon2id (Bouncy Castle), TOTP по RFC 6238, AES-256-GCM | Стандартни, проверени алгоритми; нищо собствено в криптографията |
| Web портал | React 18 + TypeScript (Vite) | Стандартен избор за админ интерфейс; текстовете са в `web/src/i18n.ts` за бъдещ френски (Канада) |
| Reverse proxy | Caddy 2 | Един порт 443 за терминали и Web, вътрешен CA, лесна конфигурация |
| Пускане | Docker Compose на Ubuntu Server 24.04 LTS | Една команда за целия сървър; поддръжка до 2029 |
| Тестове | JUnit 5 + MockMvc + истински PostgreSQL 16 (вграден, без Docker) | Тестват се договорът с терминала и правата в Web срещу реална база |

## Сигурност

TMS пази процесорни тайни и пуска зареждане на ключове, затова изискванията са като за платежна система, дори на локален
сървър.

**Тайни**
- Процесорните тайни (TSYS Authentication Code и фактори, Fiserv DID, GenKey) и TOTP тайните са криптирани в базата с
  AES-256-GCM. Главният ключ е извън базата (Docker secret `secrets/tms_master_key`) и не е в Git.
- Web показва от процесорните тайни само последните 4 знака, а на Наблюдателя – нищо.
- При старт backend-ът проверява, че главният ключ разшифрова данните в базата. С грешен ключ (напр. архив + друг
  ключ) отказва да тръгне, за да не раздава грешни конфигурации.
- App Lock: TMS пази само PBKDF2 хеш на паролата на терминала. Временната парола се показва веднъж и не се пази.

**Вход в Web**
- Пароли с Argon2id; при първи вход потребителят сменя паролата, зададена от администратор.
- Двуфакторен вход (TOTP, QR код за Google/Microsoft Authenticator) – задължителен за Администратор и Поддръжка.
  Един код не може да се ползва два пъти.
- 5 грешни опита (парола или код) → заключване за 15 минути. Сесията изтича след 30 минути без активност.
- Сесия в бисквитка `HttpOnly`, `Secure`, `SameSite=Strict`; защита от CSRF; смяна на сесията при вход.

**Права**
- 5 роли: Администратор, Оператор на файлове, Поддръжка, Мениджър на мърчанти, Наблюдател.
- Правата се проверяват в backend-а при всяка заявка, не само в интерфейса. Деактивиран потребител губи достъпа веднага.
- Мулти-организационност: потребителят вижда само своята организация (Datecs или дистрибутор), освен Администратора.
- Опасните действия (блокиране, временна парола) искат потвърждение и причина. Одитът пази кой, кога, какво, стара и
  нова стойност, без пароли и тайни.

**Терминали и мрежа**
- Наружи е отворен само порт 443 (Caddy). Базата и файловете са в затворена вътрешна мрежа.
- TMS отговаря само на регистриран SN: INVT за непознат, BLOCKED / TSY за блокиран.
- Rate limit: 60 заявки/мин на SN и 600/мин на IP (`tms.pos.rate-limit-*`).
- Продукционният профил не логва телата на заявките, тайни, хешове и ключов материал.

**Известни ограничения**
- BlueServ приема всеки сертификат и праща статичен `Authorization`. На локален сървър това е приемливо.
  Преди публичен сървър BlueServ трябва да проверява сертификата (pinning), а всеки терминал – да получи собствен токен.

## Защо на машината за разработка няма Docker

Docker не е нужен за разработката – така е направено нарочно:

- **Тестовете и локалният портал** ползват вграден PostgreSQL 16 (библиотеката zonky), който се стартира от самото
  приложение. Нужни са само JDK и Node.js – няма какво да се инсталира с администраторски права.
- **Docker Desktop за Windows** изисква администраторски права, WSL 2 или Hyper-V и рестарт, а за по-големи фирми е
  платен абонамент. Не го инсталирам без ваше решение.
- **Продукцията** работи с Docker Engine на Ubuntu Server – той е безплатен (Apache 2.0) и се инсталира на сървъра,
  не на Windows машината.

Ако искате да пробвате целия `docker-compose.yml` локално: Docker Desktop, Rancher Desktop или Podman Desktop
(безплатни алтернативи), или виртуална машина с Ubuntu Server 24.04.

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
    crypto/     AES-256-GCM за тайните, проверка на главния ключ при старт
    seed/       въвеждане от JSON (Етап 1)
    applock/    App Lock: PBKDF2, appLock в POS API, временна парола
    web/        Web API: вход (Argon2id + TOTP, сесия + CSRF), роли и права, потребители, терминали,
                мърчанти и локации, процесорни профили, одит, първи администратор
    audit/      запис в одит лога
    local/      профил local: вграден PostgreSQL + демо данни
  src/main/resources/db/migration/   Flyway (PostgreSQL 16)
  src/test/                          тестове на договора и на Web API (истински PostgreSQL, без Docker)
web/          React + TypeScript (Vite) – Web порталът (английски, текстове в src/i18n.ts)
deploy/       Caddyfile, backup.sh, restore.sh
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

Нов телефон → Administration → Reset 2FA. Чиста демо база: спри backend-а и изтрий `backend/data/pg`.
Локалният портал няма архив – това са демо данни.

## Пускане със Docker Compose (Ubuntu Server 24.04)

```bash
openssl rand -base64 32 > secrets/tms_master_key   # пази копие извън сървъра! (виж "Архивиране")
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

## Архивиране и възстановяване

### Какво се архивира автоматично

Контейнерът `backup` всяка нощ в 02:30 (`BACKUP_AT`) прави в `TMS_BACKUP_DIR`:

- `db/tms-ГГГГММДД-ЧЧММСС.dump` – пълен dump на базата (`pg_dump -Fc`); пазят се 30 дни (`BACKUP_KEEP_DAYS`);
- `files/` – копие на качените файлове (APK, фърмуер, EMV).

Архив веднага, на ръка: `docker compose run --rm backup now`.

### Какво трябва да пазите отделно (не е в архива)

| Какво | Защо |
|---|---|
| `secrets/tms_master_key` | **Най-важното.** С него са криптирани процесорните тайни и TOTP. Без него архивът се възстановява, но тайните са загубени. Пазете го на друго място от архивите (сейф, password manager), за да не е ключът до данните, които защитава. |
| `.env` | Адрес, IP, `Authorization` на терминалите, папка за архивите |
| `caddy_data` (volume) | Root сертификатът на Caddy. Без него браузърите трябва да приемат нов сертификат; терминалите приемат всеки |

### Възстановяване на същия сървър

```bash
docker compose stop backend
docker compose --profile tools run --rm restore latest        # или: restore tms-20261220-023000.dump
docker compose start backend
```

`deploy/restore.sh`:

1. проверява, че dump-ът се чете – повреден или непълен файл се отказва, без да се пипа нищо;
2. отказва, ако backend-ът е свързан към базата (спрете го първо);
3. пита за потвърждение (напишете `restore`);
4. прави предпазен dump на текущата база: `db/pre-restore-<час>.dump` (ако сте сбъркали архива – върнете него);
5. заменя базата в **една транзакция** – при грешка старата база остава непокътната;
6. копира файловете от архива (`--no-files` го пропуска);
7. показва какво е възстановено (версия на схемата, брой потребители, мърчанти, терминали, файлове, последен запис в одита).

Backend-ът трябва да тръгне със **същия главен ключ**, с който е направен архивът. С друг ключ отказва да стартира със
съобщение `The TMS master key does not match the data in the database`.

### Възстановяване на нов сървър

```bash
git clone https://github.com/lamilami/denkov_tms.git && cd denkov_tms
# сложете запазения secrets/tms_master_key и .env; нова парола за базата:
openssl rand -base64 24 > secrets/db_password
(cd web && npm ci && npm run build)
# архивите – в TMS_BACKUP_DIR от .env (напр. монтиран NAS)
docker compose up -d db
docker compose --profile tools run --rm restore latest
docker compose up -d --build
```

### Как е тествано

Целият цикъл е пуснат срещу истински PostgreSQL 16 и `tms.jar`: данни с криптирани тайни, качен файл и администратор →
`backup.sh now` → изтрит терминал, сменен мърчант, изтрити файлове и нова таблица → `restore.sh`. Проверено е:

- отказ, докато backend-ът е свързан, и отказ на повреден dump без промяна на данните;
- базата след възстановяване е същата като в архива (брой записи и контролни суми), а таблицата, създадена след
  архива, я няма; файловете са върнати; предпазният dump е създаден;
- backend-ът тръгва със същия ключ и терминалът получава разшифрованата си тайна в checkVer;
- с друг ключ backend-ът отказва да тръгне.

Проверката на ключа има и автоматичен тест (`MasterKeyCheckTest`).
