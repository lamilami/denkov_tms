import type { LifecycleAction, TerminalStatus } from './api'

/** Статуси на терминала: склад → мърчант → извън употреба. */
export const STATUS_LABELS: Record<TerminalStatus, string> = {
  IN_STOCK: 'In stock',
  IN_REPAIR: 'In repair',
  DAMAGED: 'Damaged',
  ACTIVE: 'Active',
  BLOCKED: 'Blocked',
  RETIRED: 'Retired',
}

export const STATUSES = Object.keys(STATUS_LABELS) as TerminalStatus[]

/** Действия по жизнения цикъл – същите правила като в backend-а (LifecycleAction). */
export const LIFECYCLE: Record<
  LifecycleAction,
  { label: string; from: TerminalStatus[]; danger?: boolean; description: string; confirm: string }
> = {
  RETURN_TO_STOCK: {
    label: 'Return to stock',
    from: ['ACTIVE', 'BLOCKED'],
    danger: true,
    confirm: 'Return to stock',
    description:
      'The terminal leaves the merchant. Its TID, own processor fields, processor secrets and App Lock password are removed – they belong to the merchant, not to the device. At its next check the terminal is told it is not assigned.',
  },
  SEND_TO_REPAIR: {
    label: 'Send to repair',
    from: ['IN_STOCK'],
    confirm: 'Send to repair',
    description: 'The terminal goes to the service department and cannot be given to a merchant until it is repaired.',
  },
  REPAIRED: {
    label: 'Mark as repaired',
    from: ['IN_REPAIR'],
    confirm: 'Back to stock',
    description: 'The repair is done; the terminal returns to stock and can be given to a merchant.',
  },
  MARK_DAMAGED: {
    label: 'Mark as damaged',
    from: ['IN_STOCK', 'IN_REPAIR'],
    danger: true,
    confirm: 'Mark as damaged',
    description: 'The terminal cannot be repaired. TMS stops answering it. It can still be restored to stock later.',
  },
  RESTORE: {
    label: 'Restore to stock',
    from: ['DAMAGED'],
    confirm: 'Restore',
    description: 'The terminal returns to stock and can be given to a merchant again.',
  },
  RETIRE: {
    label: 'Retire',
    from: ['IN_STOCK', 'IN_REPAIR', 'DAMAGED'],
    danger: true,
    confirm: 'Retire permanently',
    description: 'Final: the terminal is out of use and cannot be changed any more. Its history is kept.',
  },
}

export const ACTION_LABELS: Record<string, string> = {
  TERMINAL_CREATE: 'Added to stock',
  TERMINAL_UPDATE: 'Changed',
  TERMINAL_SECRET_SET: 'Secret set',
  TERMINAL_SECRET_CLEAR: 'Secret removed',
  TERMINAL_LINK: 'Linked to merchant',
  TERMINAL_UNLINK: 'Unlinked from merchant',
  TERMINAL_BLOCK: 'Blocked',
  TERMINAL_UNBLOCK: 'Unblocked',
  TERMINAL_SWAP: 'Device replaced',
  TERMINAL_RETURN_TO_STOCK: 'Returned to stock',
  TERMINAL_SEND_TO_REPAIR: 'Sent to repair',
  TERMINAL_REPAIRED: 'Repaired',
  TERMINAL_MARK_DAMAGED: 'Marked as damaged',
  TERMINAL_RESTORE: 'Restored to stock',
  TERMINAL_RETIRE: 'Retired',
  APP_LOCK_TEMP_PASSWORD: 'Temporary App Lock password',
  APP_LOCK_TEMP_EXPIRED: 'Temporary password expired',
}

export const SECRET_LABELS: Record<string, { label: string; processor: 'TSYS' | 'FISERV' }> = {
  TSYS_AUTH_CODE: { label: 'Authentication code', processor: 'TSYS' },
  TSYS_FACTOR1: { label: 'Authentication factor 1', processor: 'TSYS' },
  TSYS_FACTOR2: { label: 'Authentication factor 2', processor: 'TSYS' },
  TSYS_GENKEY: { label: 'GenKey (AMEX)', processor: 'TSYS' },
  FISERV_DID: { label: 'Datawire ID (DID)', processor: 'FISERV' },
}
