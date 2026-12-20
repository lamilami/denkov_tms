import { Fragment, useEffect, useState } from 'react'
import {
  api,
  errorText,
  FISERV_PROJECTS,
  query,
  type AuditRow,
  type Environment,
  type Organization,
  type Profile,
  type SwapCandidate,
  type TerminalDetail,
} from '../api'
import { useAuth } from '../auth'
import { fmtDate } from '../format'
import { t } from '../i18n'
import { ACTION_LABELS, SECRET_LABELS } from '../terminalStatus'
import { ErrorBox, Field } from './Common'
import { ConfigRowsEditor, emptyRow, toConfig, toRows, type Row } from './ConfigEditor'
import Modal from './Modal'
import { ModelSelect } from './ModelPicker'

// ---------- нов терминал ----------

/** Нов терминал влиза в склада. Към мърчант се свързва от страницата на мърчанта. */
export function NewTerminalDialog({ onClose, onSaved }: { onClose: () => void; onSaved: (d: TerminalDetail) => void }) {
  const { me } = useAuth()
  const [orgs, setOrgs] = useState<Organization[]>([])
  const [sn, setSn] = useState('')
  const [model, setModel] = useState('')
  const [environment, setEnvironment] = useState<Environment>('PRODUCTION')
  const [po, setPo] = useState('')
  const [notes, setNotes] = useState('')
  const [orgId, setOrgId] = useState<number | ''>(me?.organization.id ?? '')
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  useEffect(() => {
    if (me?.role === 'ADMIN') api<Organization[]>('/organizations').then(setOrgs, () => setOrgs([]))
  }, [me?.role])

  const submit = async (e: React.FormEvent) => {
    e.preventDefault()
    setBusy(true)
    setError(null)
    try {
      onSaved(
        await api<TerminalDetail>('/terminals', 'POST', {
          sn,
          model,
          environment,
          purchaseOrder: po,
          notes,
          organizationId: orgId || undefined,
        }),
      )
    } catch (err) {
      setError(errorText(err))
      setBusy(false)
    }
  }

  return (
    <Modal title="Add terminal to stock" onClose={onClose} wide>
      <form onSubmit={submit} className="stack">
        <p className="muted">
          The terminal starts in stock. Configure it, then link it to a merchant from the merchant's page – it becomes active.
        </p>
        <div className="form-grid">
          <Field label="Serial number" hint="As printed on the device">
            <input value={sn} onChange={(e) => setSn(e.target.value.toUpperCase())} required autoFocus className="mono" />
          </Field>
          <Field label="Model">
            <ModelSelect value={model} onChange={setModel} />
          </Field>
          <Field label="Environment" hint="Development terminals may receive development builds">
            <select value={environment} onChange={(e) => setEnvironment(e.target.value as Environment)}>
              <option value="PRODUCTION">Production</option>
              <option value="DEVELOPMENT">Development</option>
            </select>
          </Field>
          <Field label="Purchase order">
            <input value={po} onChange={(e) => setPo(e.target.value)} />
          </Field>
          {orgs.length > 1 && (
            <Field label="Organization">
              <select value={orgId} onChange={(e) => setOrgId(Number(e.target.value))}>
                {orgs.map((o) => (
                  <option key={o.id} value={o.id}>
                    {o.name}
                  </option>
                ))}
              </select>
            </Field>
          )}
        </div>
        <Field label="Notes">
          <textarea value={notes} onChange={(e) => setNotes(e.target.value)} rows={2} />
        </Field>
        <ErrorBox error={error} />
        <div className="actions">
          <button type="button" onClick={onClose}>
            {t('common.cancel')}
          </button>
          <button type="submit" className="primary" disabled={busy}>
            Add to stock
          </button>
        </div>
      </form>
    </Modal>
  )
}

// ---------- редакция ----------

export function TerminalEditDialog({
  terminal: d,
  onClose,
  onSaved,
}: {
  terminal: TerminalDetail
  onClose: () => void
  onSaved: (d: TerminalDetail) => void
}) {
  const { me } = useAuth()
  const canMoveOrg = me?.role === 'ADMIN' && !d.locationId && ['IN_STOCK', 'IN_REPAIR', 'DAMAGED'].includes(d.status)
  const [orgs, setOrgs] = useState<Organization[]>([])
  const [orgId, setOrgId] = useState(d.organization.id)
  const [model, setModel] = useState(d.model ?? '')
  const [environment, setEnvironment] = useState<Environment>(d.environment)
  const [po, setPo] = useState(d.purchaseOrder ?? '')
  const [notes, setNotes] = useState(d.notes ?? '')
  const [tid, setTid] = useState(d.tid ?? '')
  const [processor, setProcessor] = useState(d.processor ?? '')
  const [project, setProject] = useState(d.fiservProject ?? '')
  const [profileId, setProfileId] = useState<number>(d.processorProfileId ?? 0)
  const [heartbeat, setHeartbeat] = useState(String(d.heartbeatIntervalMin))
  const [rows, setRows] = useState<Row[]>(() => [...toRows(d.processorConfig), emptyRow()])
  const [profiles, setProfiles] = useState<Profile[]>([])
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  useEffect(() => {
    if (canMoveOrg) api<Organization[]>('/organizations').then(setOrgs, () => setOrgs([]))
  }, [canMoveOrg])

  useEffect(() => {
    if (!processor) {
      setProfiles([])
      return
    }
    api<Profile[]>(`/profiles?processor=${processor}`).then(
      // Профилът трябва да е общ шаблон или на организацията на терминала.
      (list) => setProfiles(list.filter((p) => !p.organization || p.organization.id === orgId)),
      () => setProfiles([]),
    )
  }, [processor, orgId])

  const submit = async (e: React.FormEvent) => {
    e.preventDefault()
    const { config, error } = toConfig(rows)
    if (error) {
      setError(error)
      return
    }
    setBusy(true)
    setError(null)
    try {
      onSaved(
        await api<TerminalDetail>(`/terminals/${d.id}`, 'PATCH', {
          organizationId: canMoveOrg ? orgId : undefined,
          model,
          environment,
          purchaseOrder: po,
          notes,
          tid,
          processor,
          fiservProject: processor === 'FISERV' ? project : '',
          processorProfileId: profileId,
          processorConfig: config,
          heartbeatIntervalMin: Number(heartbeat),
        }),
      )
    } catch (err) {
      setError(errorText(err))
      setBusy(false)
    }
  }

  const profile = profiles.find((p) => p.id === profileId)

  return (
    <Modal title={`Edit ${d.sn}`} onClose={onClose} wide>
      <form onSubmit={submit} className="stack">
        <h3>Device</h3>
        <div className="form-grid">
          <Field label="Model">
            <ModelSelect value={model} onChange={setModel} current={d.model} />
          </Field>
          <Field label="Environment">
            <select value={environment} onChange={(e) => setEnvironment(e.target.value as Environment)}>
              <option value="PRODUCTION">Production</option>
              <option value="DEVELOPMENT">Development</option>
            </select>
          </Field>
          <Field label="Purchase order">
            <input value={po} onChange={(e) => setPo(e.target.value)} />
          </Field>
          <Field label="Heartbeat interval" hint="Minutes, 1–1440">
            <input value={heartbeat} onChange={(e) => setHeartbeat(e.target.value)} inputMode="numeric" />
          </Field>
          {canMoveOrg && orgs.length > 1 && (
            <Field label="Organization" hint="Only for a terminal in stock">
              <select value={orgId} onChange={(e) => setOrgId(Number(e.target.value))}>
                {orgs.map((o) => (
                  <option key={o.id} value={o.id}>
                    {o.name}
                  </option>
                ))}
              </select>
            </Field>
          )}
        </div>
        <Field label="Notes">
          <textarea value={notes} onChange={(e) => setNotes(e.target.value)} rows={2} />
        </Field>

        <h3>Processor</h3>
        <div className="form-grid">
          <Field label="Terminal ID (TID)" hint="Unique within the merchant">
            <input value={tid} onChange={(e) => setTid(e.target.value)} className="mono" />
          </Field>
          <Field label="Processor">
            <select
              value={processor}
              onChange={(e) => {
                setProcessor(e.target.value)
                setProfileId(0)
              }}
            >
              <option value="">—</option>
              <option value="TSYS">TSYS</option>
              <option value="FISERV">Fiserv</option>
            </select>
          </Field>
          {processor === 'FISERV' && (
            <Field label="Fiserv project" hint={profile?.fiservProject ? `Profile: ${profile.fiservProject}` : undefined}>
              <select value={project} onChange={(e) => setProject(e.target.value)}>
                <option value="">{profile?.fiservProject ? 'From the profile' : '—'}</option>
                {FISERV_PROJECTS.map((p) => (
                  <option key={p}>{p}</option>
                ))}
              </select>
            </Field>
          )}
          <Field label="Processor profile" hint="Shared fields for many terminals">
            <select value={profileId} onChange={(e) => setProfileId(Number(e.target.value))} disabled={!processor}>
              <option value={0}>None</option>
              {profiles.map((p) => (
                <option key={p.id} value={p.id}>
                  {p.name}
                  {p.organization ? '' : ' (global)'}
                </option>
              ))}
            </select>
          </Field>
        </div>
        <div>
          <h3>Own processor fields</h3>
          <p className="muted small">
            Values only for this terminal (e.g. terminal number). They override the profile. Secrets are set separately.
          </p>
        </div>
        <ConfigRowsEditor rows={rows} onChange={setRows} />
        <ErrorBox error={error} />
        <div className="actions">
          <button type="button" onClick={onClose}>
            {t('common.cancel')}
          </button>
          <button type="submit" className="primary" disabled={busy}>
            {t('common.save')}
          </button>
        </div>
      </form>
    </Modal>
  )
}

// ---------- тайни ----------

/** Тайните се записват, но не се четат – след запис се виждат последните 4 знака. */
export function SecretsDialog({
  terminal: d,
  onClose,
  onSaved,
}: {
  terminal: TerminalDetail
  onClose: () => void
  onSaved: (d: TerminalDetail) => void
}) {
  const [values, setValues] = useState<Record<string, string>>({})
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState<string | null>(null)
  const kinds = Object.entries(SECRET_LABELS).filter(([, s]) => !d.processor || s.processor === d.processor)
  const current = (kind: string) => d.secrets?.find((s) => s.kind === kind)

  const save = async (kind: string) => {
    setBusy(kind)
    setError(null)
    try {
      onSaved(await api<TerminalDetail>(`/terminals/${d.id}/secrets/${kind}`, 'PUT', { value: values[kind] ?? '' }))
      setValues({ ...values, [kind]: '' })
    } catch (err) {
      setError(errorText(err))
    } finally {
      setBusy(null)
    }
  }

  const clear = async (kind: string) => {
    if (!window.confirm(`Remove ${SECRET_LABELS[kind].label} from ${d.sn}?`)) return
    setBusy(kind)
    setError(null)
    try {
      onSaved(await api<TerminalDetail>(`/terminals/${d.id}/secrets/${kind}`, 'DELETE'))
    } catch (err) {
      setError(errorText(err))
    } finally {
      setBusy(null)
    }
  }

  return (
    <Modal title={`Processor secrets – ${d.sn}`} onClose={onClose} wide>
      <div className="stack">
        <p className="muted">
          Secrets are stored encrypted and are never shown again – only their last 4 characters. Enter a new value to replace one.
        </p>
        <div className="secret-list">
          {kinds.map(([kind, s]) => {
            const c = current(kind)
            return (
              <div className="secret-row" key={kind}>
                <div>
                  <strong>{s.label}</strong>
                  <div className="muted small mono">{c ? `•••• ${c.last4 ?? ''} · ${fmtDate(c.updatedAt)}` : 'Not set'}</div>
                </div>
                <input
                  type="password"
                  autoComplete="off"
                  placeholder={c ? 'New value' : 'Value'}
                  value={values[kind] ?? ''}
                  onChange={(e) => setValues({ ...values, [kind]: e.target.value })}
                />
                <button className="primary" disabled={busy !== null || !(values[kind] ?? '').trim()} onClick={() => void save(kind)}>
                  Save
                </button>
                <button disabled={busy !== null || !c} onClick={() => void clear(kind)}>
                  Remove
                </button>
              </div>
            )
          })}
        </div>
        <ErrorBox error={error} />
        <div className="actions">
          <button className="primary" onClick={onClose}>
            {t('common.close')}
          </button>
        </div>
      </div>
    </Modal>
  )
}

// ---------- подмяна на устройство ----------

export function SwapDialog({
  terminal: d,
  onClose,
  onSwapped,
}: {
  terminal: TerminalDetail
  onClose: () => void
  onSwapped: (d: TerminalDetail) => void
}) {
  const [q, setQ] = useState('')
  const [items, setItems] = useState<SwapCandidate[] | null>(null)
  const [selected, setSelected] = useState<number | null>(null)
  const [oldStatus, setOldStatus] = useState<'IN_REPAIR' | 'DAMAGED'>('IN_REPAIR')
  const [rkl, setRkl] = useState(true)
  const [reason, setReason] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  useEffect(() => {
    const h = setTimeout(() => {
      api<SwapCandidate[]>(`/terminals/${d.id}/swap-candidates` + query({ q })).then(setItems, (e) => setError(errorText(e)))
    }, 250)
    return () => clearTimeout(h)
  }, [d.id, q])

  const chosen = items?.find((c) => c.id === selected)

  const submit = async () => {
    setBusy(true)
    setError(null)
    try {
      onSwapped(
        await api<TerminalDetail>(`/terminals/${d.id}/swap`, 'POST', {
          replacementId: selected,
          oldDeviceStatus: oldStatus,
          requestRkl: rkl,
          reason: reason.trim(),
        }),
      )
    } catch (err) {
      setError(errorText(err))
      setBusy(false)
    }
  }

  return (
    <Modal title={`Replace device ${d.sn}`} onClose={onClose} wide>
      <div className="stack">
        <p className="muted">
          The replacement takes over the merchant, TID {d.tid ? <span className="mono">{d.tid}</span> : null}, processor settings,
          secrets and the App Lock password. {d.sn} goes to repair or is marked as damaged, without any merchant data.
        </p>
        <input placeholder="Search stock by SN or purchase order" value={q} onChange={(e) => setQ(e.target.value)} autoFocus />
        <div className="pick-list">
          {items === null && <p className="muted">{t('common.loading')}</p>}
          {items?.length === 0 && <p className="muted">No terminals in stock in {d.organization.name}.</p>}
          {items?.map((c) => (
            <label key={c.id} className="pick pick-swap">
              <input type="radio" name="replacement" checked={selected === c.id} onChange={() => setSelected(c.id)} />
              <span className="mono strong">{c.sn}</span>
              <span className={c.model === d.model ? '' : 'warn-text'}>{c.model ?? '—'}</span>
              <span className="muted">{c.purchaseOrder ? `PO ${c.purchaseOrder}` : ''}</span>
              <span className="muted">{c.environment === 'DEVELOPMENT' ? 'DEV' : ''}</span>
            </label>
          ))}
        </div>
        {chosen && chosen.model !== d.model && (
          <div className="warning-box">
            {chosen.sn} is a {chosen.model ?? 'different'} model, {d.sn} is {d.model ?? 'unknown'}. Check that the same software fits.
          </div>
        )}
        <div className="form-grid">
          <Field label={`${d.sn} goes to`}>
            <select value={oldStatus} onChange={(e) => setOldStatus(e.target.value as 'IN_REPAIR' | 'DAMAGED')}>
              <option value="IN_REPAIR">Repair</option>
              <option value="DAMAGED">Damaged (not repairable)</option>
            </select>
          </Field>
          <label className="check">
            <input type="checkbox" checked={rkl} onChange={(e) => setRkl(e.target.checked)} /> Request remote key loading for the new
            device
          </label>
        </div>
        <Field label={t('common.reason')} hint={t('common.reasonHint')}>
          <textarea value={reason} onChange={(e) => setReason(e.target.value)} rows={2} required />
        </Field>
        <ErrorBox error={error} />
        <div className="actions">
          <button onClick={onClose}>{t('common.cancel')}</button>
          <button className="primary" disabled={busy || !selected || !reason.trim()} onClick={() => void submit()}>
            Replace {d.sn}
            {chosen ? ` with ${chosen.sn}` : ''}
          </button>
        </div>
      </div>
    </Modal>
  )
}

// ---------- история ----------

export function TerminalHistory({ terminalId, version }: { terminalId: number; version: number }) {
  const [rows, setRows] = useState<AuditRow[] | null>(null)
  const [open, setOpen] = useState<number | null>(null)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    api<AuditRow[]>(`/terminals/${terminalId}/history`).then(setRows, (e) => setError(errorText(e)))
  }, [terminalId, version])

  if (error) return <ErrorBox error={error} />
  if (!rows) return <p className="muted">{t('common.loading')}</p>
  if (rows.length === 0) return <p className="muted">No changes recorded yet.</p>
  return (
    <div className="table-wrap">
      <table className="grid">
        <thead>
          <tr>
            <th>Time</th>
            <th>User</th>
            <th>Action</th>
            <th>Reason</th>
            <th />
          </tr>
        </thead>
        <tbody>
          {rows.map((a) => (
            <Fragment key={a.id}>
              <tr>
                <td className="nowrap">{fmtDate(a.at)}</td>
                <td>{a.username ?? <span className="muted">system</span>}</td>
                <td>{ACTION_LABELS[a.action] ?? a.action}</td>
                <td>{a.reason ?? '—'}</td>
                <td>
                  {(a.oldValue != null || a.newValue != null) && (
                    <button className="link" onClick={() => setOpen(open === a.id ? null : a.id)}>
                      {open === a.id ? 'Hide' : 'Details'}
                    </button>
                  )}
                </td>
              </tr>
              {open === a.id && (
                <tr className="details-row">
                  <td colSpan={5}>
                    <div className="diff">
                      {a.oldValue != null && (
                        <div>
                          <h3>Before</h3>
                          <pre>{JSON.stringify(a.oldValue, null, 2)}</pre>
                        </div>
                      )}
                      {a.newValue != null && (
                        <div>
                          <h3>After</h3>
                          <pre>{JSON.stringify(a.newValue, null, 2)}</pre>
                        </div>
                      )}
                    </div>
                  </td>
                </tr>
              )}
            </Fragment>
          ))}
        </tbody>
      </table>
    </div>
  )
}

// ---------- меню с действия ----------

export function ActionMenu({ label, items }: { label: string; items: { label: string; danger?: boolean; onClick: () => void }[] }) {
  const [open, setOpen] = useState(false)
  useEffect(() => {
    if (!open) return
    const close = () => setOpen(false)
    window.addEventListener('click', close)
    return () => window.removeEventListener('click', close)
  }, [open])
  if (items.length === 0) return null
  return (
    <div className="menu-wrap">
      <button
        onClick={(e) => {
          e.stopPropagation()
          setOpen(!open)
        }}
        aria-haspopup="menu"
        aria-expanded={open}
      >
        {label} ▾
      </button>
      {open && (
        <div className="menu" role="menu">
          {items.map((i) => (
            <button key={i.label} role="menuitem" className={i.danger ? 'menu-danger' : ''} onClick={i.onClick}>
              {i.label}
            </button>
          ))}
        </div>
      )}
    </div>
  )
}
