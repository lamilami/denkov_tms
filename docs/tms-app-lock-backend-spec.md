# BlueServ App Lock Password – TMS Backend Requirements

Version: draft 2 · 2026-12-20 · Audience: TMS backend team
Based on: TMS POS API Integration V1.5 (09-11-2026) and its Postman collection

| Draft | Date | Changes |
| --- | --- | --- |
| 1 | 2026-12-03 | First version |
| 2 | 2026-12-20 | Aligned with V1.5: exact V2 paths, `SUCC`/`FAIL` retCodes, the V2 checkVer response layout (`xparams`, `priority`), the retCodes that carry `appLock`, the Authorization header and an optional `appLockVersion` in saveHB |

## 1. Goal

BlueServ asks for a password when the app starts (the "app lock"). Today:

- The app is distributed as an APK.
- A new install starts with the default password `1234`.
- A reinstall, or clearing the app's data or cache, resets the password to `1234` again.
- A merchant who forgets the password has no way to recover it.

TMS will become the place where each terminal's app lock password is kept, by terminal serial number (SN). This gives us two things:

1. **Reinstall-proof password.** After a reinstall or a data wipe, the terminal gets its password back from TMS, so `1234` no longer works.
2. **Recovery.** Support identifies the merchant by SN in TMS and issues a one-time temporary password. The merchant must change it at the next login.

**TMS never receives, stores or returns a plain-text password**, except for the temporary password, which is shown once to the support operator (section 5).

## 2. Password hash format

The terminal and TMS use the same algorithm. TMS only needs it to create the hash of a temporary password (section 5).

| Item | Value |
| --- | --- |
| Algorithm | PBKDF2-HMAC-SHA256 |
| Password encoding | UTF-8 |
| Salt | 16 random bytes, new for every password |
| Iterations | 100 000 (sent with every hash, so it can be raised later) |
| Derived key length | 32 bytes |
| Encoding in JSON | lowercase hex (`salt` 32 chars, `hash` 64 chars) |

## 3. Data stored by TMS per terminal (by SN)

| Field | Type | Description |
| --- | --- | --- |
| `hash` | string (hex) | Current password hash |
| `salt` | string (hex) | Salt of the current hash |
| `iterations` | int | PBKDF2 iterations |
| `version` | int | Increases by 1 on every change (on the terminal or in TMS) |
| `mustChange` | bool | `true` while a temporary password is active |
| `updatedAt` | datetime (UTC) | Time of the last change |
| `updatedBy` | string | `TERMINAL`, or the TMS user who issued the temporary password |

No record for an SN means that no password has been set yet. The terminal then uses the default password and asks the merchant to set a new one.

## 4. API changes

All changes are additions to the existing V2 API. New fields are optional, so older BlueServ versions are not affected.

**Paths.** BlueServ uses the paths from the V1.5 Postman collection. Today they work against DEV (`https://35.154.44.222:8075`):

| API | Path |
| --- | --- |
| Check Version 2 | `POST /sxtms/online/tms/v2/{sn}/checkVer` |
| Heartbeat 2 | `POST /sxtms/online/tms/v2/saveHB` |
| New: App Lock | `POST /sxtms/online/tms/v2/{sn}/appLock` |

The V1.5 text writes `/{sn}/v2/checkVer` and `v2/SaveHB`. BlueServ follows the collection; see question 1 in section 8.

**Same rules as the other V2 calls:** HTTPS, the `Authorization` header (V1.5, "Authorization"), a JSON body (`Content-Type: application/json`) and the `retCode`/`retMsg` pair in the response.

### 4.1 checkVer – response: new object `appLock`

The request stays as it is in V1.5 (Check Version 2).

Add `appLock` at the top level of the response, next to `xparams`, when TMS has a record for this SN. Leave it out when there is no record.

**Which retCodes carry `appLock`.** The password must reach the terminal even when there is nothing to install, so `appLock` is returned with:

| retCode | `appLock` |
| --- | --- |
| `SUCC` | yes |
| `NCAV` (No Configuration Available) | yes |
| `FAIL` (No Updates.) | yes |
| `INVT`, `NYAS`, `BLOCKED`, `INVALID_PROCESSOR`, `INVALID_MERCHANT_ID`, `INVALID_TERMINAL_ID` | no |

Example (Fiserv; `appInfos`, `configuration` and `xparams` exactly as in V1.5):

```json
{
  "retCode": "SUCC",
  "retMsg": "Check for successful update",
  "appInfos": [
    { "appIdentifier": "FR", "appNewVer": "3.0.23.13", "appUpFlag": "Y", "appDownURL": "https://.../BLUPADP5_FW_3.0.23.13_S.bin", "priority": "1" }
  ],
  "configuration": { "processor": "...", "merchant": { ... }, "processorConfig": { ... } },
  "xparams": {
    "checkVerInterval": "1440",
    "heartInterval": "720",
    "autoRkl": "false",
    "rklRequestId": ""
  },
  "appLock": {
    "hash": "9f2c...e1",
    "salt": "a1b2c3d4e5f60718293a4b5c6d7e8f90",
    "iterations": 100000,
    "version": 7,
    "mustChange": false
  }
}
```

Types in `appLock`: `iterations` and `version` are JSON numbers and `mustChange` is a JSON boolean. Please do not send them as strings (as `"autoRkl": "true"` is in V1.5).

Terminal behaviour, for reference:

- If `appLock.version` is higher than the local version, the terminal replaces its local hash.
- If `mustChange` is `true`, the terminal accepts the temporary password, then asks the merchant for a new one immediately.

### 4.2 New endpoint: set password from the terminal

`POST /sxtms/online/tms/v2/{sn}/appLock`

The terminal calls this endpoint when the merchant changes the password, including after a temporary password.

Request:

```json
{
  "terminal": {
    "serialNumber": "3127977777",
    "merchantId": "RCTST0000060430",
    "terminalId": "00000002",
    "processor": "TSYS",
    "model": "Bluecash-50"
  },
  "appLock": {
    "hash": "5d41...9c",
    "salt": "0f1e2d3c4b5a69788796a5b4c3d2e1f0",
    "iterations": 100000,
    "baseVersion": 7
  }
}
```

`terminal` is the same object as in Check Version 2. `baseVersion` is `0` when TMS has no record for this SN yet (first password).

Response:

| retCode | retMsg | When | Body |
| --- | --- | --- | --- |
| `SUCC` | Password updated. | The change is stored | `"appLock": { "version": 8 }` |
| `VERSION_CONFLICT` | Password changed in TMS. | `baseVersion` is not the stored `version` | The current `appLock` object, as in 4.1 |
| `INVT`, `NYAS`, `BLOCKED` | As in V1.5 | Unknown, not associated or blocked terminal | No `appLock` |
| `FAIL` | Update failed. | Any other error | No `appLock` |

`VERSION_CONFLICT` is a proposed name; the other codes already exist in V1.5.

```json
{ "retCode": "SUCC", "retMsg": "Password updated.", "appLock": { "version": 8 } }
```

Rules:

- Accept the change only if `baseVersion` equals the stored `version`. On success, store the new hash and salt, set `version = baseVersion + 1`, set `mustChange = false`, `updatedBy = TERMINAL`, and return the new version.
- If `baseVersion` differs, for example because support issued a temporary password in the meantime, reject the change with `VERSION_CONFLICT` and return the current `appLock` object so the terminal can sync.
- The SN in the URL and in `terminal.serialNumber` must match, and the terminal must be registered. This is the same check as for Check Version 2.

If the terminal is offline, it keeps the change locally and sends it later. It retries after the next successful heartbeat.

### 4.3 saveHB – optional additions

These are nice-to-haves and are not required for the first version. Both are additions to the Heartbeat 2 request; an empty or missing value means "not reported", like the `rkl` object in V1.5.

**a) `versions.appLockVersion`: faster delivery of a temporary password.**

```json
"versions": { "apkVersion": "...", "appVersion": "...", "firmwareVersion": "...", "androidVersion": "...", "configVersion": "...", "appLockVersion": 7 }
```

If the stored `version` is higher than `appLockVersion`, TMS returns `UAY` in the heartbeat response. The terminal then runs Check Version 2 and receives the new hash without the merchant tapping "Check TMS".

**b) `appLockEvents`: monitoring in TMS.**

```json
"appLockEvents": [
  { "time": "2026-12-03T10:15:00.000Z", "type": "FAILED" },
  { "time": "2026-12-03T10:16:00.000Z", "type": "LOCKOUT" }
]
```

`type` is one of `FAILED`, `LOCKOUT`, `PASSWORD_CHANGED`, `TEMP_PASSWORD_USED`. `time` uses the same format as `activity.timestamp`.

## 5. TMS web UI: temporary password

The web UI needs one action in the terminal's page. Password management in the web UI is not needed: the merchant changes the password on the terminal.

**Button "Issue temporary password"**

1. Support identifies the caller. The terminal's lock screen shows its SN (and its Terminal ID, if set). The operator checks in TMS that the SN belongs to the caller's merchant, using MID, merchant name and the contact details on file.
2. The operator clicks the button and enters a reason (mandatory).
3. TMS generates a random temporary password: 8 characters, digits and upper-case letters, without the ambiguous characters 0/O and 1/I.
4. TMS shows the password **once** to the operator. It is never stored and cannot be displayed again.
5. TMS stores its hash (section 2) with `mustChange = true` and `version + 1`.
6. The merchant taps "Check TMS" on the lock screen. The terminal runs Check Version 2, receives the new hash and accepts the temporary password. With 4.3 a), the next heartbeat also triggers this.

Requirements:

- **Permission:** a separate role permission for this action.
- **Audit log:** an entry for every temporary password, recording TMS user, time, SN, MID and reason. The password itself is never logged.
- **Status:** the terminal's page shows whether a password is set, `mustChange`, `version`, `updatedAt` and `updatedBy`. It never shows the hash.

## 6. Security requirements

- All calls use HTTPS only and need the `Authorization` header, the same as the existing V2 API.
- No plain-text password is stored in the database or in logs, and none is returned by any API.
- `appLock` is returned only to the terminal with that SN. It is never shown in the web UI or in exports.
- A temporary password expires if it is not used within 72 hours. After that, checkVer returns the previous hash again. *(To be confirmed with the BlueServ team.)*

## 7. Out of scope

- Biometrics and lock-screen behaviour on the terminal, which BlueServ implements.
- The Settings password. A later version will decide whether it uses the same mechanism.

## 8. Open questions for the backend team

1. V1.5 gives two forms of the V2 paths: the text says `/{sn}/v2/checkVer` and `v2/SaveHB`; the Postman collection uses `/v2/{sn}/checkVer` and `/v2/saveHB`. Which one is final, also for production? The new `appLock` endpoint should follow the same form.
2. Is a new endpoint (`v2/{sn}/appLock`) acceptable, or do you prefer to carry the change inside saveHB?
3. Is `VERSION_CONFLICT` acceptable as the retCode for a version conflict (4.2)?
4. Is the 72-hour expiry of a temporary password feasible?
5. Can 4.3 a) (`appLockVersion` → `UAY`) be part of the first version?
6. When will these fields be in the official TMS POS API document (V1.6)? BlueServ adds them only after that.
