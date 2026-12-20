import { useState, type ReactNode } from 'react'
import { errorText } from '../api'
import { t } from '../i18n'
import { STATUS_LABELS } from '../terminalStatus'
import Modal from './Modal'

export function StatusBadge({ status }: { status: string }) {
  const label = (STATUS_LABELS as Record<string, string>)[status] ?? status
  return <span className={`badge badge-${status.toLowerCase()}`}>{label}</span>
}

export function EnvBadge({ environment }: { environment: string }) {
  return environment === 'DEVELOPMENT' ? <span className="badge badge-dev" title="Development terminal – may receive development builds">DEV</span> : null
}

export function OnlineDot({ online }: { online: boolean }) {
  return <span className={`dot ${online ? 'dot-on' : 'dot-off'}`} title={online ? 'Online' : 'Offline'} />
}

export function ErrorBox({ error }: { error: string | null }) {
  return error ? <div className="error-box">{error}</div> : null
}

export function Pager({
  page,
  size,
  total,
  onPage,
}: {
  page: number
  size: number
  total: number
  onPage: (p: number) => void
}) {
  const pages = Math.max(1, Math.ceil(total / size))
  const from = total === 0 ? 0 : page * size + 1
  const to = Math.min(total, (page + 1) * size)
  return (
    <div className="pager">
      <span>
        {from}–{to} of {total}
      </span>
      <button disabled={page <= 0} onClick={() => onPage(page - 1)}>
        ‹ Prev
      </button>
      <span>
        Page {page + 1} / {pages}
      </span>
      <button disabled={page + 1 >= pages} onClick={() => onPage(page + 1)}>
        Next ›
      </button>
    </div>
  )
}

export function Field({ label, hint, children }: { label: string; hint?: string; children: ReactNode }) {
  return (
    <label className="field">
      <span className="field-label">{label}</span>
      {children}
      {hint && <span className="field-hint">{hint}</span>}
    </label>
  )
}

/** Опасно действие: потвърждение + задължителна причина (записва се в одит лога). */
export function ReasonDialog({
  title,
  description,
  confirmLabel,
  danger,
  onConfirm,
  onClose,
}: {
  title: string
  description: ReactNode
  confirmLabel: string
  danger?: boolean
  onConfirm: (reason: string) => Promise<void>
  onClose: () => void
}) {
  const [reason, setReason] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  const submit = async (e: React.FormEvent) => {
    e.preventDefault()
    setBusy(true)
    setError(null)
    try {
      await onConfirm(reason.trim())
    } catch (err) {
      setError(errorText(err))
      setBusy(false)
    }
  }

  return (
    <Modal title={title} onClose={onClose}>
      <form onSubmit={submit} className="stack">
        <div className="muted">{description}</div>
        <Field label={t('common.reason')} hint={t('common.reasonHint')}>
          <textarea value={reason} onChange={(e) => setReason(e.target.value)} rows={3} autoFocus required />
        </Field>
        <ErrorBox error={error} />
        <div className="actions">
          <button type="button" onClick={onClose}>
            {t('common.cancel')}
          </button>
          <button type="submit" className={danger ? 'danger' : 'primary'} disabled={busy || !reason.trim()}>
            {confirmLabel}
          </button>
        </div>
      </form>
    </Modal>
  )
}

export function KeyValues({ rows }: { rows: [string, ReactNode][] }) {
  return (
    <dl className="kv">
      {rows.map(([k, v]) => (
        <div key={k}>
          <dt>{k}</dt>
          <dd>{v === null || v === undefined || v === '' ? '—' : v}</dd>
        </div>
      ))}
    </dl>
  )
}
