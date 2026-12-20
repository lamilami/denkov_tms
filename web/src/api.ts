// Клиент към Web API-то: сесия в бисквитка, CSRF токенът от XSRF-TOKEN отива в X-XSRF-TOKEN.

export class ApiError extends Error {
  constructor(
    public status: number,
    message: string,
  ) {
    super(message)
  }
}

function csrfToken(): string {
  const m = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]*)/)
  return m ? decodeURIComponent(m[1]) : ''
}

type Method = 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE'

export async function api<T>(path: string, method: Method = 'GET', body?: unknown): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (body !== undefined) headers['Content-Type'] = 'application/json'
  if (method !== 'GET') headers['X-XSRF-TOKEN'] = csrfToken()

  const res = await fetch(`/api${path}`, {
    method,
    headers,
    credentials: 'same-origin',
    body: body !== undefined ? JSON.stringify(body) : undefined,
  })
  return handle<T>(res, path)
}

/** Качване на файл (multipart). Content-Type с boundary го слага браузърът. */
export async function upload<T>(path: string, form: FormData): Promise<T> {
  const res = await fetch(`/api${path}`, {
    method: 'POST',
    headers: { Accept: 'application/json', 'X-XSRF-TOKEN': csrfToken() },
    credentials: 'same-origin',
    body: form,
  })
  return handle<T>(res, path)
}

async function handle<T>(res: Response, path: string): Promise<T> {
  const text = await res.text()
  const data = text ? safeJson(text) : null
  if (!res.ok) {
    const err = data && typeof data === 'object' && 'error' in data ? String((data as { error: unknown }).error) : ''
    if (res.status === 401 && !path.startsWith('/auth/')) window.dispatchEvent(new Event('tms:signed-out'))
    throw new ApiError(res.status, err || res.statusText || 'Request failed')
  }
  return data as T
}

function safeJson(text: string): unknown {
  try {
    return JSON.parse(text)
  } catch {
    return null
  }
}

export function query(params: Record<string, string | number | undefined | null>): string {
  const q = new URLSearchParams()
  for (const [k, v] of Object.entries(params)) if (v !== undefined && v !== null && v !== '') q.set(k, String(v))
  const s = q.toString()
  return s ? `?${s}` : ''
}

export function errorText(e: unknown): string {
  return e instanceof Error ? e.message : String(e)
}

// ---------- Типове на API-то ----------

export type Role = 'ADMIN' | 'FILE_OPERATOR' | 'SUPPORT' | 'MERCHANT_MANAGER' | 'VIEWER'
export const ROLES: Role[] = ['ADMIN', 'FILE_OPERATOR', 'SUPPORT', 'MERCHANT_MANAGER', 'VIEWER']

export type Permission =
  | 'USERS_MANAGE'
  | 'ORGANIZATIONS_MANAGE'
  | 'MODELS_MANAGE'
  | 'AUDIT_VIEW'
  | 'TERMINALS_VIEW'
  | 'TERMINAL_BLOCK'
  | 'APP_LOCK_TEMP_PASSWORD'
  | 'SECRETS_LAST4'
  | 'MERCHANTS_VIEW'
  | 'MERCHANTS_MANAGE'
  | 'PROFILES_VIEW'
  | 'PROFILES_MANAGE'
  | 'TERMINALS_MANAGE'
  | 'SECRETS_MANAGE'
  | 'TERMINAL_SWAP'
  | 'IMPORTS'
  | 'UPDATES_VIEW'
  | 'UPDATES_MANAGE'
  | 'MONITORING_VIEW'

export interface Organization {
  id: number
  name: string
  type: 'DATECS' | 'DISTRIBUTOR'
}

export interface Me {
  id: number
  username: string
  role: Role
  organization: Organization
  permissions: Permission[]
  mustChangePassword: boolean
}

export interface LoginResponse {
  status: 'OK' | 'TOTP_REQUIRED' | 'TOTP_SETUP'
  otpauthUri?: string
  secret?: string
}

export interface Page<T> {
  items: T[]
  total: number
  page: number
  size: number
}

export type TerminalStatus = 'IN_STOCK' | 'IN_REPAIR' | 'DAMAGED' | 'ACTIVE' | 'BLOCKED' | 'RETIRED'
export type Environment = 'PRODUCTION' | 'DEVELOPMENT'
export type LifecycleAction = 'SEND_TO_REPAIR' | 'REPAIRED' | 'MARK_DAMAGED' | 'RESTORE' | 'RETURN_TO_STOCK' | 'RETIRE'

export interface SwapCandidate {
  id: number
  sn: string
  model: string | null
  environment: Environment
  purchaseOrder: string | null
}

export interface TerminalRow {
  id: number
  sn: string
  tid: string | null
  mid: string | null
  merchant: string | null
  organization: string
  processor: string | null
  model: string | null
  status: TerminalStatus
  online: boolean
  lastSeenAt: string | null
  apkVersion: string | null
  firmwareVersion: string | null
  environment: Environment
}

export interface AppLockStatus {
  passwordSet: boolean
  mustChange: boolean
  version: number
  updatedAt: string | null
  updatedBy: string | null
  tempExpiresAt: string | null
}

export interface TerminalDetail {
  id: number
  sn: string
  tid: string | null
  model: string | null
  status: TerminalStatus
  online: boolean
  lastSeenAt: string | null
  lastIp: string | null
  heartbeatIntervalMin: number
  organization: Organization
  merchant: Record<string, string | null> | null
  processor: string | null
  fiservProject: string | null
  processorProfile: string | null
  processorProfileId: number | null
  environment: Environment
  purchaseOrder: string | null
  notes: string | null
  locationId: number | null
  processorConfig: Record<string, unknown>
  secrets: { kind: string; last4: string | null; updatedAt: string }[] | null
  versions: Record<string, string | null>
  heartbeats: {
    receivedAt: string
    battery: number | null
    charging: boolean | null
    commType: string | null
    lastStan: string | null
    lastTxnAt: string | null
  }[]
  updates: {
    campaign: string
    appIdentifier: string
    version: string
    state: string
    offeredAt: string
    finishedAt: string | null
    description: string | null
  }[]
  rkl: { id: string; status: string; createdAt: string; reportedAt: string | null; errorText: string | null }[]
  appLock: AppLockStatus
}

export interface IssuedTemporaryPassword {
  password: string
  version: number
  expiresAt: string
}

export interface UserRow {
  id: number
  username: string
  email: string | null
  role: Role
  organization: Organization
  enabled: boolean
  totpEnrolled: boolean
  lockedUntil: string | null
  mustChangePassword: boolean
  lastLoginAt: string | null
  createdAt: string
}

export interface MerchantRow {
  id: number
  mid: string
  name: string
  organization: Organization
  phone: string | null
  mcc: string | null
  locations: number
  terminals: number
}

export interface LinkedTerminal {
  id: number
  sn: string
  tid: string | null
  model: string | null
  processor: string | null
  status: TerminalStatus
  online: boolean
  lastSeenAt: string | null
}

export interface Location {
  id: number
  name: string
  address: string | null
  city: string | null
  state: string | null
  postalCode: string | null
  timezone: string | null
  receiptLine1: string | null
  receiptLine2: string | null
  terminals: LinkedTerminal[]
}

export interface Merchant {
  id: number
  mid: string
  name: string
  organization: Organization
  phone: string | null
  mcc: string | null
  currencyCode: string | null
  countryCode: string | null
  merchantType: string | null
  qsrLimit: number | null
  notes: string | null
  createdAt: string
  updatedAt: string
  locations: Location[]
}

export type ConfigValue = string | number | boolean

export interface Profile {
  id: number
  name: string
  processor: 'TSYS' | 'FISERV'
  fiservProject: string | null
  organization: Organization | null
  config: Record<string, ConfigValue>
  terminals: number
  createdAt: string
  updatedAt: string
  editable: boolean
}

export const FISERV_PROJECTS = ['RDA059', 'RDA068', 'RDA074', 'RDA075']

export interface AuditRow {
  id: number
  at: string
  username: string | null
  organization: string | null
  action: string
  entityType: string
  entityId: string | null
  oldValue: unknown
  newValue: unknown
  reason: string | null
  sourceIp: string | null
}

// ---------- CSV импорт ----------

export type ImportType = 'MERCHANTS' | 'TERMINALS_STOCK' | 'TERMINALS_ASSIGN'
export type ImportStatus = 'VALIDATED' | 'APPLYING' | 'APPLIED' | 'CANCELLED' | 'EXPIRED'
export type ImportRowStatus = 'OK' | 'ERROR' | 'APPLIED' | 'FAILED' | 'SKIPPED'

export interface ImportColumn {
  name: string
  required: boolean
  description: string
  aliases: string[]
}

export interface ImportTypeInfo {
  type: ImportType
  label: string
  description: string
  columns: ImportColumn[]
  dynamicColumns: string | null
}

export interface ImportRow {
  line: number
  status: ImportRowStatus
  item: string | null
  action: string | null
  message: string | null
}

export interface ImportJob {
  id: number
  type: ImportType
  organization: Organization
  fileName: string
  status: ImportStatus
  total: number
  valid: number
  errors: number
  applied: number
  failed: number
  createdAt: string
  createdBy: string
  finishedAt: string | null
  finishedBy: string | null
  hasSecrets: boolean
  rows: ImportRow[] | null
}

// ---------- Организации (Администрация) ----------

export interface OrganizationAdmin {
  id: number
  name: string
  type: 'DATECS' | 'DISTRIBUTOR'
  contactName: string | null
  contactPhone: string | null
  contactEmail: string | null
  address: string | null
  notes: string | null
  enabled: boolean
  users: number
  merchants: number
  terminals: number
  createdAt: string
}

// ---------- Модели (Администрация) ----------

export type DeviceType = 'ANDROID' | 'NON_ANDROID'

export interface TerminalModel {
  id: number
  name: string
  manufacturer: string | null
  deviceType: DeviceType
  description: string | null
  /** Неактивен: остава на терминалите си, но не се избира за нови. */
  enabled: boolean
  terminals: number
  files: number
  createdAt: string
}

// ---------- Файлове и кампании ----------

export const APP_TYPES = ['APK', 'FR', 'PINPAD', 'CEMV', 'CLEMV', 'CPAKEY', 'CLAKEY'] as const
export type AppType = (typeof APP_TYPES)[number]

export interface FileItem {
  id: number
  appIdentifier: AppType
  version: string
  size: number
  md5: string
  sha256: string
  originalName: string | null
  status: 'DRAFT' | 'PUBLISHED' | 'ARCHIVED'
  environment: Environment
  models: string[]
  notes: string | null
  createdBy: string | null
  createdAt: string
  publishedAt: string | null
  campaigns: number
  activeCampaigns: number
}

export interface CampaignTarget {
  all: boolean
  organizationIds: number[]
  models: string[]
  processors: string[]
  sns: string[]
}

export interface CampaignCounts {
  targeted: number
  waiting: number
  upToDate: number
  offered: number
  downloaded: number
  succeeded: number
  failed: number
}

export type CampaignStatus = 'DRAFT' | 'ACTIVE' | 'PAUSED' | 'CANCELLED' | 'COMPLETED'

export interface Campaign {
  id: number
  name: string
  file: { id: number; appIdentifier: AppType; version: string; environment: Environment; models: string[] }
  target: CampaignTarget
  targetSummary: string
  priority: number
  startsAt: string
  status: CampaignStatus
  notes: string | null
  createdBy: string | null
  createdAt: string
  finishedAt: string | null
  counts: CampaignCounts
}

export interface TargetPreview {
  targeted: number
  incompatible: number
  sample: string[]
}

export type CampaignTerminalState = 'WAITING' | 'UP_TO_DATE' | 'OFFERED' | 'DOWNLOADED' | 'SUCC' | 'FAIL'

export interface CampaignTerminal {
  id: number
  sn: string
  model: string | null
  organization: string
  merchant: string | null
  reportedVersion: string | null
  state: CampaignTerminalState
  offeredAt: string | null
  finishedAt: string | null
  description: string | null
  lastSeenAt: string | null
}

// ---------- Мониторинг ----------

export interface MonitoringSummary {
  total: number
  byStatus: Partial<Record<TerminalStatus, number>>
  online: number
  offline: number
  neverSeen: number
  noContact24h: number
  noContact7d: number
  lowBattery: number
  apkVersions: { label: string; count: number }[]
  firmwareVersions: { label: string; count: number }[]
  updatesSucceeded7d: number
  updatesFailed7d: number
  updatesInProgress: number
  activeCampaigns: number
  rklPending: number
  rklFailed30d: number
  appLockTemporary: number
  newTerminalsThisWeek: number
  newTerminalsLastWeek: number
  newMerchantsThisWeek: number
  newMerchantsLastWeek: number
  generatedAt: string
}

export interface FleetRow {
  id: number
  sn: string
  tid: string | null
  organization: string
  merchant: string | null
  status: TerminalStatus
  online: boolean
  lastSeenAt: string | null
  heartbeatAt: string | null
  battery: number | null
  charging: boolean | null
  commType: string | null
  lastStan: string | null
  lastTxnAt: string | null
  apkVersion: string | null
  firmwareVersion: string | null
  heartbeatIntervalMin: number
}

/** Качване с напредък (fetch няма прогрес при качване). */
export function uploadWithProgress<T>(path: string, form: FormData, onProgress: (fraction: number) => void): Promise<T> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest()
    xhr.open('POST', `/api${path}`)
    xhr.withCredentials = true
    xhr.setRequestHeader('Accept', 'application/json')
    xhr.setRequestHeader('X-XSRF-TOKEN', csrfToken())
    xhr.upload.onprogress = (e) => e.lengthComputable && onProgress(e.loaded / e.total)
    xhr.onload = () => {
      const data = xhr.responseText ? safeJson(xhr.responseText) : null
      if (xhr.status >= 200 && xhr.status < 300) resolve(data as T)
      else {
        const err = data && typeof data === 'object' && 'error' in data ? String((data as { error: unknown }).error) : ''
        reject(new ApiError(xhr.status, err || xhr.statusText || 'Upload failed'))
      }
    }
    xhr.onerror = () => reject(new ApiError(0, 'Network error during upload'))
    xhr.send(form)
  })
}

export function fmtBytes(n: number): string {
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`
  if (n < 1024 * 1024 * 1024) return `${(n / 1024 / 1024).toFixed(1)} MB`
  return `${(n / 1024 / 1024 / 1024).toFixed(2)} GB`
}
