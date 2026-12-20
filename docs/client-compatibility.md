# Съвместимост с клиента BlueServ – миграция без следа за терминала

> **Статус: предварителен анализ (20.12.2026), не е завършен.** Целта: терминалът да не усети, че вместо стария TMS
> (tmsdat.datecs.bg) отговаря Denkov TMS – същите адреси, формати и кодове.
>
> Източник: кодът на клиента в `Blueserv04` – `datecs_tms` (протоколът: `TMSAPIClient.kt`, `TmsV2.kt`,
> `APIDataModel.kt`, `TmsHeartbeat.kt`, `TmsClient.kt`, `TmsUpdates.kt`, `TmsDownloader.kt`, `TmsUtils.kt`) и
> договорните му тестове `TmsApiContractTest.kt` – в тях са примерните отговори на истинския сървър.
> Приложението `datecs_bs` ползва протокола през `datecs_tms`.

## Резюме

| # | Заявка | Състояние при нас | Тежест |
|---|---|---|---|
| 1 | `saveHB` – отговор | друг формат: клиентът не вижда нито блокиране (TSY), нито обновление (UAY) | **критично** |
| 2 | `upResult` – заявка | не разчитаме `headMsg` / `bodyMsg` – всеки резултат се записва като FAIL | **критично** |
| 3 | `registration` | не намираме SN (`terminalSno`), отговорът е в друг формат – DID не се записва | **критично** |
| 4 | `checkVer` – `configuration` | други имена на полетата на мърчанта и на TSYS тайните – терминалът не получава MID/TID, име, адрес, ключове | **критично** |
| 5 | Формат на версиите | APK `X.Y.Z`, фърмуер/PINPAD `W.X.Y.Z`, EMV – цяло число; друг формат клиентът никога не инсталира | важно |
| 6 | `checkVer` – `appInfos` | липсват полетата от V1 (`extFiles` и др.) – работи, но не е като стария сървър | ниско |
| 7 | `serverstatus` | липсва `strResponse` – клиентът само го логва | ниско |
| 8 | `zenData` | не връщаме `url` към записания отчет | среден (да се провери къде се ползва) |

Транспортът (адрес, TLS, Authorization, пътищата) е съвместим – при условията в следващия раздел.

## Транспорт

- **Адрес:** `https://{serverUrl}/`, където `serverUrl` е „host:port“ от настройките на терминала. Примерите на
  стария сървър са на порт **7500** (`https://tmsdat.datecs.bg:7500/...`). Терминалът не може да научи нов адрес
  от сървъра – за миграция без следа новият сървър трябва да отговаря на **същото име и порт** (смяна на DNS
  записа или пренасочване от стария адрес).
- **TLS:** клиентът приема всеки сертификат и не проверява името на хоста (`TMSAPIClient.getTmsHttpClient`) –
  нов сертификат не пречи. Протокол TLS 1.2 (`SSLContext.getInstance("TLSv1.2")`) – Caddy го поддържа.
  *Бележка за BlueServ:* това е слабост (MITM) – след миграцията клиентът трябва да започне да проверява сертификата.
- **Authorization:** един и същ статичен ключ във всяка заявка (и GET), без „Basic“. Нашият `PosFilter` сравнява
  целия хедър с `tms.pos.authorization` – в продукция стойността трябва да е **точно ключът от клиента**
  (задава се в `.env`, не в Git).
- **Пътища:** `checkVer` и `saveHB` – под настройката „TMS API Path“ (по подразбиране `/sxtms/online/tms/v2`);
  `serverstatus`, `registration`, `{sn}/upResult`, `zenData` – твърдо под `/sxtms/online/tms`. Нашите пътища съвпадат.
- **Сваляне:** GET към пълния `appDownURL` (с Authorization), прогрес по `Content-Length`. Пътят може да е
  различен от стария (`/sxtms/online/tms/fileDownload/<име>`), но последната част на адреса трябва да е името
  на файла – клиентът го праща обратно в `upResult` (`file`). Клиентът не проверява `paramMd5` (нито `datecs_tms`,
  нито `datecs_bs`).

## Заявки

### 1. saveHB – отговор (критично)

Старият сървър връща текст с **буквално** `<GS>` (не символа 0x1D):

```
<GS>200<GS><GS><GS>1001<GS><GS>TSN<GS><GS>UAN<GS><GS>VALID_PROCESSOR<GS><GS>
```

Клиентът (`TmsUtils.parseTerminalStatusResponse`) заменя `<GS>` с 0x1D, разделя, **маха празните части** и чете по
позиция: [0] `200`, [1] `1001` (или `Success`), [2] **TSY/TSN** (блокиран), [3] **UAY/UAN** (има обновление),
[4] **VALID_PROCESSOR / INVALID_PROCESSOR**. Действа само по [2], [3] и [4].

Ние връщаме `UAY<0x1D>Update available` – клиентът чете [2] = „“ и [3] = „“: **блокирането, обновленията и RKL
през heartbeat не работят.** Трябва винаги всичките пет полета, в този ред.

Да се провери: какво връща старият сървър за непознат SN (`TmsWrongSnRealServerTest.kt`).

### 2. upResult – заявка (критично)

Form поле `message` с JSON:

```json
{"headMsg":{"oid":"<TID>","productType":"APOS","firmwareVer":"…"},
 "bodyMsg":{"upCommType":"G","appInfos":[{"upAppIdentifier":"FR","file":"<име от appDownURL>",
   "upVer":"3.0.23.13","upRet":"SUCC","upRetDesc":"SUCCESS","upDuration":"95"}]}}
```

Отговор на стария сървър: `{"retCode":"SUCC","retMsg":"Upload Success."}`, при грешка `{"retCode":"FAIL","retMsg":"Upload Failed."}`.
Клиентът приема резултата за предаден само при HTTP 2xx **и** `retCode` SUCC – иначе го пази и праща отново
след успешен heartbeat.

Ние търсим `appIdentifier` / `result` на първо ниво – при истинското съобщение не намираме нищо, целият текст
става „резултат“ и **всяко обновление се записва като FAIL** (на първия ред на терминала). Трябва да се чете
`bodyMsg.appInfos[]` (`upAppIdentifier`, `upVer`, `upRet`, `upRetDesc`, `upDuration`).

### 3. registration (критично)

Заявка: `{"terminalId":"…","terminalSno":"<SN>","merchantId":"…","did":"…"}` – за TSYS `did` е GenKey.
Отговори на стария сървър:

| Случай | Тяло |
|---|---|
| успех | `{"message":"Registered successfully!","messageCode":"tms.update.success","status":"200","responseObject":[]}` |
| грешка | същата форма, `status` "400" и `messageCode` `tms.did.not.found`, `tms.update.error` или `tms.did.exists` (понякога и с HTTP 400) |

Ние търсим SN в `sn` / `serialNumber` / `terminalSn` – **не и в `terminalSno`**, връщаме `retCode` / `retMsg`, а
GenKey на TSYS бихме записали като Fiserv DID. Трябва: SN от `terminalSno`, отговорите на стария сървър,
TSYS → тайна `TSYS_GENKEY`.

### 4. checkVer – configuration (критично)

Пример на стария сървър (съкратен):

```json
{"retCode":"SUCC","retMsg":"Check for successful update",
 "appInfos":[{"appIdentifier":"FR","appNewVer":"3.0.23.13","appUpFlag":"Y","appUpMethod":"Y","fileSize":null,
   "appDownURL":"https://…/sxtms/online/tms/fileDownload/BLUPADP5_FW_3.0.23.13_S.bin","delUpFlag":"0",
   "paramMd5":null,"paramUpFlag":"Y","extFiles":[],"downMtInfos":"","priority":"2"}],
 "configuration":{"processor":"TSYS_DATECS LTD","merchant":{"merchantId":"671313113"},"processorConfig":{"isAmex":"1"}},
 "xparams":{"checkVerInterval":"1440","heartInterval":"720"}}
```

Имената, които клиентът чете (`TmsV2.kt`), срещу нашите:

| Обект | Клиентът чете | Ние пращаме |
|---|---|---|
| merchant | `merchantId`, `terminalId`, `merchantName`, `merchantLocation`, `add`, `merchantPhone`, `storeNumber`, `bottomOption1`, `bottomOption2`, `merchnatType` (sic; и `merchantType`), `modelName`, `mcc`, `currencyCode`, `countryCode`, `qsrLimit` | `mid`, `tid`, `name`, `address`, `phone`, `receiptLine1`, `receiptLine2`, `city`, `state`, `zip`, `timezone`, `merchantType`, `mcc`, `currencyCode`, `countryCode`, `qsrLimit` |
| processorConfig – TSYS | `developerId`, `appIdTsys`, `acquirerBinTsys`, `agentBankTsys`, `agentChainTsys`, `merchantCity`, `merchantState`, `merchantTimezoneTsys`, `cityCode`, `terminalNumber`, `isAmex`, `authenticationCodeTSYS`, `authenticationFactor1TSYS`, `authenticationFactor2TSYS`, `genKeyTsys` (само показва) | тайните като `authenticationCode`, `factor1`, `factor2`, `genKey`; шаблоните ни ползват `bin`, `agentBank`, `agentChain` |
| processorConfig – Fiserv | `appId`, `groupId`, `tppId`, `serviceId`, `datawireUrl` (и `dataWireUrl`), `avsPostalCode`, `cvv`, `timeout`, `kernelVersion`, `appVersion`, `version`, `deviceId` (и `didFiserv`, `did`) | тайната като `did` – съвпада |
| processor | всяко име, което съдържа FISERV / TSYS (старият: „TSYS_DATECS LTD“); пази го и го праща обратно в `terminal.processor` | `TSYS` / `FISERV` – работи |

Коментарът в клиента казва, че `currencyCode` и `countryCode` са **буквени** (USD, USA), а в демо данните ни са
цифрови (840) – да се провери в `datecs_bs/.../tms/TmsConfigPreferences.kt` какво точно се записва.

### 5. Формат на версиите (важно)

Клиентът (`TmsUpdates`, `TmsUtils.shouldUpdateVersion`) сравнява само версии с точния брой точки:

| Вид | Формат | Пример |
|---|---|---|
| APK | `X.Y.Z` (2 точки) | 17.2.0 |
| FR / FW, PINPAD | `W.X.Y.Z` (3 точки) | 3.0.23.13 |
| CEMV, CLEMV, CPAKEY, CLAKEY | цяло число (точките се махат) | 12 |

При друг формат обновлението **никога не се инсталира**, а TMS ще го предлага безкрайно. Порталът трябва да
проверява формата при качване (демо фърмуерът ни `1.0.9` е грешен). Клиентът приема и `FW` като фърмуер.

### 6–8. Дребни разлики

- **appInfos:** да пращаме и `appUpMethod`, `delUpFlag`, `paramUpFlag`, `extFiles: []`, `downMtInfos: ""`;
  `fileSize`, `heartInterval`, `checkVerInterval` – като текст; `retMsg` „Check for successful update“.
  Неуспех: `{"retCode":"INVT","retMsg":"Invalid TerminalId.","appInfos":[],"configuration":null,"xparams":null}`.
- **serverstatus:** `{"strResponse":"Server is UP and Running."}`.
- **zenData:** form поле `data`; старият сървър записва текста като файл и връща
  `{"url":"https://…:7500/fileDownload/<време>.txt"}`.
- **appLock** (новото поле от tms-app-lock-backend-spec.md) – клиентът 12.0.4 го пропуска (Gson), без проблем.

## Какво остава за проверка

1. `datecs_bs/.../tms/TmsConfigPreferences.kt` – кои полета от `configuration` се записват и в какъв формат.
2. `TmsUi.kt`, `AppTmsHost.kt` – къде се ползват `zenData` (url) и отговорът на `registration`; повторното
   изпращане на upResult.
3. Адресът и портът по подразбиране в настройките на `datecs_bs`.
4. `TmsWrongSnRealServerTest.kt` – отговорите на истинския сървър за непознат SN.
5. `TmsRkl.kt`, `tms/rkl/RklModels.kt` – RKL командата и отчетът (`NO_PKI`, `PENDING`, `IN_PROGRESS`, `SUCCESS`,
   `TIMEOUT`, `ERROR`, `INTERRUPTED`) срещу нашия `RklRepository`.
6. Нашият разбор на `versions` (`ReportedVersions`) и на `deviceState` / `activity` в heartbeat
   (`batteryLevel`, `lastTxnDateTime`, `configVersion` „CEMV-x|CLEMV-x|…“).
7. Старата версия на BlueServ (до 11.x) – дали ползва други заявки (V1 checkVer, `xParams`).

## План за поправките

1. Отговорът на `saveHB` – точно като стария (буквално `<GS>`, петте полета).
2. `upResult` – разбор на `headMsg` / `bodyMsg`, отговорите „Upload Success.“ / „Upload Failed.“.
3. `registration` – `terminalSno`, отговорите на стария сървър, GenKey за TSYS.
4. `checkVer` – имената в `merchant` и `processorConfig`, тайните, полетата от V1, текстовете.
5. `serverstatus`, `zenData`.
6. Проверка на формата на версията при качване на файл.
7. Договорни тестове с точните заявки и отговори от `TmsApiContractTest.kt`.
8. Миграцията: същото име и порт, ключът за Authorization, пренасяне на данните (MID/TID/DID) от стария TMS.
