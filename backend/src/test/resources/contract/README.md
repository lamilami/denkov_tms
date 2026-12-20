# Заявки за тестовете на договора

**Внимание:** файловете тук са синтетични, написани по описанието в заданието.
Заданието изисква реални JSON заявки, записани от BlueServ 17.0.0 (checkVer, saveHB, upResult, registration).
Щом има запис от терминал (профил `dev` логва телата пълно), замени съответния файл; `"__SN__"` се подменя от тестовете.

| Файл | Заявка |
|---|---|
| `checkVer.json` | POST {apiPath}/{sn}/checkVer |
| `checkVer-tolerant.json` | същото, с `xParams`, `merchnatType`, `"true"` като текст |
| `saveHB.json` | POST {apiPath}/saveHB |
| `saveHB-rkl.json` | saveHB с отчет за RKL (`__RKL__` се подменя) |
| `upResult-succ.json` | стойност на form полето `message` |
| `registration.json` | POST /sxtms/online/tms/registration |
