# POS API – предположения за сверка с V1.5

Заданието изисква POS API-то да следва **TMS POS API V1.5** байт по байт. При създаването на проекта
официалният документ, `datecs_tms/docs/tms-flow.md` и записи от BlueServ 17.0.0 не бяха налични.
Затова някои формати са предположения. В кода те са означени с `TODO(V1.5)`
(`grep -rn "TODO(V1.5)" backend/src`).

| # | Къде | Предположение | Файл |
|---|---|---|---|
| 1 | serverstatus – отговор | `{retCode, retMsg, status:"UP", serverTime, version}` | `pos/PosController.kt` |
| 2 | registration – заявка/отговор | `terminal.sn` или `sn` + `did`; отговор `{retCode, retMsg}`; DID се записва криптиран | `pos/PosServices.kt` |
| 3 | checkVer – `versions` | ключове `apk, app, firmware, android, pinpad, cemv, clemv, cpakey, clakey` (+ варианти) | `terminal/TerminalRepository.kt` |
| 4 | checkVer – `configuration.merchant` | `mid, tid, name, address, city, state, zip, mcc, currencyCode, countryCode, phone, merchantType, receiptLine1/2, qsrLimit, timezone` | `pos/CheckVerService.kt` |
| 5 | checkVer – `processorConfig` | JSON на шаблона + JSON на терминала се пращат както са записани; тайните са под `authenticationCode, factor1, factor2, did, genKey` | `pos/PosProtocol.kt` (`SecretKind`) |
| 6 | checkVer – флагове в `appInfos` | не се пращат | `pos/CheckVerService.kt` |
| 7 | saveHB – отговор | `<статус><GS><съобщение>`; кодове `TSY`, `UAY` (от заданието), `OK` и `INVT` (предположение) | `pos/PosProtocol.kt` (`HeartbeatReply`) |
| 8 | saveHB – `deviceState`, `activity` | `battery, charging, commType`; `lastStan, lastTxnTime` | `heartbeat/HeartbeatRepository.kt` |
| 9 | saveHB – `rkl` | `requestId, status, errorCode, errorText` | `rkl/RklRepository.kt` |
| 10 | upResult – form `message` | JSON `{appIdentifier, appNewVer, result, upDuration, desc}`; ако не е JSON – целият текст е резултатът | `pos/PosServices.kt` |
| 11 | zenData – form `data` | пази се суров в `terminal_report`; SN се търси, ако е JSON | `pos/PosServices.kt` |
| 12 | appDownURL | `https://{host}/sxtms/online/tms/download/{token}/{APP}-{версия}.{ext}` | `update/DownloadService.kt` |
| 13 | Authorization | проверява се само при POST; GET serverstatus и свалянето (защитено с токен) са без него | `pos/PosFilter.kt` |

## Решения, взети тук (за вписване във V1.6)

- **UAY и при чакащ RKL.** `autoRkl` идва само в checkVer, затова heartbeat връща UAY и когато има неизпратена RKL заявка.
- **autoRkl се праща, докато терминалът не докладва** първия статус за този `rklRequestId` в heartbeat (най-много 7 дни).
- **След FAIL файлът не се предлага отново** в същата кампания (без безкраен цикъл). Нов опит = нова кампания.
- **Токенът за сваляне е за (терминал, файл), а не за една заявка.** Той е валиден 24 ч. и се преизползва, за да работи възобновяването с Range. Статусът DOWNLOADED се записва, когато заявка стигне последния байт.
- **Дублиран heartbeat** = същото тяло от същия терминал в рамките на 60 s. Не се записва втори ред.

## Разлики, които показва tms-app-lock-backend-spec.md (draft 2, 20.12.2026)

Спецификацията за App Lock е писана по V1.5 и по Postman колекцията. Примерът в нея се различава от
предположенията тук. Трябва да се сверят, преди терминал да се свърже:

| Къде | В спецификацията (по V1.5) | Тук сега |
|---|---|---|
| checkVer без обновления | `retCode: "FAIL"`, `retMsg: "No Updates."` | `SUCC` с празен `appInfos` |
| checkVer `retMsg` при SUCC | `"Check for successful update"` | `"Success"` |
| `appInfos[]` | `appIdentifier, appNewVer, appUpFlag, appDownURL, priority` (низ) | `appIdentifier, appNewVer, fileSize, appDownURL, paramMd5` |
| `xparams` | `checkVerInterval, heartInterval, autoRkl, rklRequestId` – всички като низове, `rklRequestId: ""` при липса | `heartInterval` (число), `autoRkl` (boolean), без `rklRequestId` при липса |
| `versions` | `apkVersion, appVersion, firmwareVersion, androidVersion, configVersion` | четат се (варианти), `configVersion` не се пази |
| `terminal` | `serialNumber, merchantId, terminalId, processor, model` | `serialNumber` се чете; останалите не се ползват |

App Lock (`appLock` в checkVer, `POST v2/{sn}/appLock`, `VERSION_CONFLICT`) е направен по спецификацията.
Решения тук: при изтичане на временна парола (72 ч., `tms.app-lock.temp-password-ttl`) checkVer връща предишния
хеш с нова версия; ако преди нея не е имало парола, временната остава активна. Повторена заявка с вече записания
хеш връща `SUCC` (отговорът може да се е изгубил).

## Статуси на терминала (склад) – отговор към терминала

От V5 терминалът има складов жизнен цикъл. Отговорите на POS API са решение тук (за вписване във V1.6):

| Статус | checkVer / appLock | saveHB |
|---|---|---|
| `IN_STOCK`, `IN_REPAIR` | `NYAS` („Terminal is in stock“) | `OK` |
| `ACTIVE` | както досега | както досега |
| `BLOCKED` | `BLOCKED` | `TSY` |
| `DAMAGED`, `RETIRED` | `INVT` („Terminal is not in service“) | `INVT` |

Development файл (`package_file.environment = DEVELOPMENT`) се предлага само на терминал със среда `DEVELOPMENT`.

## appInfos – appUpFlag и priority (кампании)

От V8 всеки елемент на `appInfos` в checkVer носи и `appUpFlag: "Y"` и `priority` (текст, `"1"` = инсталира се
първи), както в примера на V1.5 (tms-app-lock-backend-spec.md, 4.1). Редът идва от полето **Install order** на
кампанията; елементите са подредени по него. Значението на `appUpFlag` ≠ "Y" не е известно – трябва да се свери с V1.5.

Файл с попълнени модели (`package_file.models`) се предлага само на терминал от тези модели.
