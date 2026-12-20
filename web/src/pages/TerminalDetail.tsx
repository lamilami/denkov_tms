import { useCallback, useEffect, useState } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { api, errorText, type IssuedTemporaryPassword, type LifecycleAction, type TerminalDetail } from '../api'
import { useAuth } from '../auth'
import { EnvBadge, ErrorBox, KeyValues, OnlineDot, ReasonDialog, StatusBadge } from '../components/Common'
import Modal from '../components/Modal'
import { ActionMenu, SecretsDialog, SwapDialog, TerminalEditDialog, TerminalHistory } from '../components/TerminalForms'
import { dash, fmtAgo, fmtDate } from '../format'
import { t } from '../i18n'
import { LIFECYCLE, SECRET_LABELS } from '../terminalStatus'

type Dialog = null | 'block' | 'unblock' | 'temp' | 'edit' | 'secrets' | 'swap' | { action: LifecycleAction }

export default function TerminalDetailPage() {
  const { id } = useParams()
  const { can } = useAuth()
  const navigate = useNavigate()
  const [d, setD] = useState<TerminalDetail | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [dialog, setDialog] = useState<Dialog>(null)
  const [issued, setIssued] = useState<IssuedTemporaryPassword | null>(null)
  const [notice, setNotice] = useState<string | null>(null)
  const [version, setVersion] = useState(0) // презарежда историята след промяна

  const load = useCallback(() => {
    setError(null)
    api<TerminalDetail>(`/terminals/${id}`).then(setD, (e) => setError(errorText(e)))
  }, [id])

  useEffect(load, [load])

  const updated = (next: TerminalDetail) => {
    setD(next)
    setVersion((v) => v + 1)
  }

  if (error && !d) {
    return (
      <div className="page">
        <Link to="/terminals" className="back">
          ‹ {t('nav.terminals')}
        </Link>
        <ErrorBox error={error} />
      </div>
    )
  }
  if (!d) return <div className="page muted">{t('common.loading')}</div>

  const atMerchant = d.status === 'ACTIVE' || d.status === 'BLOCKED'
  const retired = d.status === 'RETIRED'

  const block = async (reason: string) => {
    updated(await api<TerminalDetail>(`/terminals/${d.id}/${dialog === 'block' ? 'block' : 'unblock'}`, 'POST', { reason }))
    setDialog(null)
  }

  const issue = async (reason: string) => {
    const r = await api<IssuedTemporaryPassword>(`/terminals/${d.id}/app-lock/temporary-password`, 'POST', { reason })
    setDialog(null)
    setIssued(r)
    load()
    setVersion((v) => v + 1)
  }

  const runLifecycle = async (action: LifecycleAction, reason: string) => {
    updated(await api<TerminalDetail>(`/terminals/${d.id}/lifecycle`, 'POST', { action, reason }))
    setDialog(null)
  }

  const menu: { label: string; danger?: boolean; onClick: () => void }[] = []
  if (can('TERMINAL_BLOCK') && d.status === 'ACTIVE') menu.push({ label: 'Block terminal', danger: true, onClick: () => setDialog('block') })
  if (can('TERMINAL_BLOCK') && d.status === 'BLOCKED') menu.push({ label: 'Unblock terminal', onClick: () => setDialog('unblock') })
  if (can('TERMINALS_MANAGE')) {
    for (const [action, a] of Object.entries(LIFECYCLE) as [LifecycleAction, (typeof LIFECYCLE)[LifecycleAction]][]) {
      if (a.from.includes(d.status)) menu.push({ label: a.label, danger: a.danger, onClick: () => setDialog({ action }) })
    }
  }

  const v = d.versions
  const lifecycleDialog = dialog && typeof dialog === 'object' ? LIFECYCLE[dialog.action] : null

  return (
    <div className="page">
      <Link to="/terminals" className="back">
        ‹ {t('nav.terminals')}
      </Link>
      <header className="page-head">
        <div>
          <h1 className="mono">
            {d.sn} <EnvBadge environment={d.environment} />
          </h1>
          <div className="subtitle">
            <StatusBadge status={d.status} />
            <span>
              <OnlineDot online={d.online} /> {d.online ? 'Online' : 'Offline'} · last seen {fmtAgo(d.lastSeenAt)}
            </span>
          </div>
        </div>
        <div className="actions">
          {can('TERMINALS_MANAGE') && !retired && <button onClick={() => setDialog('edit')}>Edit</button>}
          {can('TERMINAL_SWAP') && atMerchant && d.locationId && <button onClick={() => setDialog('swap')}>Replace device</button>}
          {can('APP_LOCK_TEMP_PASSWORD') && atMerchant && (
            <button className="primary" onClick={() => setDialog('temp')}>
              Issue temporary password
            </button>
          )}
          <ActionMenu label="More" items={menu} />
        </div>
      </header>

      {notice && (
        <div className="notice-box">
          {notice}{' '}
          <button className="link" onClick={() => setNotice(null)}>
            Dismiss
          </button>
        </div>
      )}
      {d.status === 'IN_STOCK' && (
        <div className="info-box">
          In stock. Configure the terminal (Edit, Secrets), then link it to a merchant from the merchant's page – it becomes active.
        </div>
      )}

      <div className="cards">
        <section className="card">
          <h2>Identification</h2>
          <KeyValues
            rows={[
              ['Serial number', <span className="mono">{d.sn}</span>],
              ['Terminal ID', d.tid && <span className="mono">{d.tid}</span>],
              ['Model', d.model],
              ['Environment', d.environment === 'DEVELOPMENT' ? 'Development' : 'Production'],
              ['Organization', d.organization.name],
              ['Purchase order', d.purchaseOrder],
              ['Last seen', fmtDate(d.lastSeenAt)],
              ['Last IP', d.lastIp],
              ['Heartbeat interval', `${d.heartbeatIntervalMin} min`],
            ]}
          />
          {d.notes && <p className="notes">{d.notes}</p>}
        </section>

        <section className="card">
          <h2>Merchant</h2>
          {d.merchant ? (
            <KeyValues
              rows={[
                ['MID', <span className="mono">{d.merchant.mid}</span>],
                [
                  'Name',
                  can('MERCHANTS_VIEW') && d.merchant.id ? <Link to={`/merchants/${d.merchant.id}`}>{d.merchant.name}</Link> : d.merchant.name,
                ],
                // Локацията се показва само при мърчант с няколко обекта.
                ...(Number(d.merchant.locationCount ?? 0) > 1 ? ([['Location', d.merchant.location]] as [string, string | null][]) : []),
                ['Address', [d.merchant.address, d.merchant.city, d.merchant.state, d.merchant.postalCode].filter(Boolean).join(', ')],
                ['Phone', d.merchant.phone],
                ['MCC', d.merchant.mcc],
              ]}
            />
          ) : (
            <p className="muted">Not assigned to a merchant.</p>
          )}
        </section>

        <section className="card">
          <h2>App Lock</h2>
          <KeyValues
            rows={[
              ['Password', d.appLock.passwordSet ? 'Set' : 'Not set (default password)'],
              ['Must change', d.appLock.mustChange ? <span className="badge badge-blocked">Temporary password active</span> : 'No'],
              ['Version', d.appLock.passwordSet ? String(d.appLock.version) : null],
              ['Updated', fmtDate(d.appLock.updatedAt)],
              ['Updated by', d.appLock.updatedBy],
              ['Temporary expires', d.appLock.tempExpiresAt ? fmtDate(d.appLock.tempExpiresAt) : null],
            ]}
          />
        </section>

        <section className="card">
          <div className="card-head">
            <h2>Processor</h2>
            {can('SECRETS_MANAGE') && !retired && (
              <button className="link" onClick={() => setDialog('secrets')}>
                Secrets…
              </button>
            )}
          </div>
          <KeyValues
            rows={[
              ['Processor', d.processor],
              ['Fiserv project', d.fiservProject],
              ['Profile', d.processorProfile],
              ...Object.entries(d.processorConfig).map(([k, val]) => [k, <span className="mono">{dash(val)}</span>] as [string, JSX.Element]),
              ...(d.secrets ?? []).map(
                (s) =>
                  [SECRET_LABELS[s.kind]?.label ?? s.kind, <span className="mono">{s.last4 ? `•••• ${s.last4}` : '—'}</span>] as [
                    string,
                    JSX.Element,
                  ],
              ),
            ]}
          />
          {d.secrets === null && <p className="muted small">Processor secrets are hidden for your role.</p>}
        </section>

        <section className="card">
          <h2>Versions</h2>
          <KeyValues
            rows={[
              ['APK', v.apk],
              ['App', v.app],
              ['Firmware', v.firmware],
              ['Android', v.android],
              ['PIN pad', v.pinpad],
              ['Contact EMV', v.cemv],
              ['Contactless EMV', v.clemv],
              ['CA keys (contact)', v.cpakey],
              ['CA keys (contactless)', v.clakey],
              ['Reported', fmtDate(v.updatedAt)],
            ]}
          />
        </section>
      </div>

      <section className="card">
        <h2>Heartbeat history</h2>
        <Table
          empty="No heartbeats yet."
          head={['Received', 'Battery', 'Charging', 'Connection', 'Last STAN', 'Last transaction']}
          rows={d.heartbeats.map((h) => [
            fmtDate(h.receivedAt),
            h.battery === null ? '—' : `${h.battery}%`,
            h.charging === null ? '—' : h.charging ? 'Yes' : 'No',
            dash(h.commType),
            dash(h.lastStan),
            fmtDate(h.lastTxnAt),
          ])}
        />
      </section>

      <section className="card">
        <h2>Updates</h2>
        <Table
          empty="No updates offered."
          head={['Campaign', 'File', 'Version', 'State', 'Offered', 'Finished', 'Details']}
          rows={d.updates.map((u) => [u.campaign, u.appIdentifier, u.version, u.state, fmtDate(u.offeredAt), fmtDate(u.finishedAt), dash(u.description)])}
        />
      </section>

      <section className="card">
        <h2>Remote key loading</h2>
        <Table
          empty="No RKL requests."
          head={['Request', 'Status', 'Created', 'Reported', 'Error']}
          rows={d.rkl.map((r) => [r.id, r.status, fmtDate(r.createdAt), fmtDate(r.reportedAt), dash(r.errorText)])}
        />
      </section>

      <section className="card">
        <h2>History</h2>
        <TerminalHistory terminalId={d.id} version={version} />
      </section>

      {(dialog === 'block' || dialog === 'unblock') && (
        <ReasonDialog
          title={dialog === 'block' ? `Block ${d.sn}` : `Unblock ${d.sn}`}
          description={
            dialog === 'block'
              ? 'The terminal will show the block on its Welcome screen and will stop receiving configuration and updates.'
              : 'The terminal will receive configuration and updates again.'
          }
          confirmLabel={dialog === 'block' ? 'Block' : 'Unblock'}
          danger={dialog === 'block'}
          onConfirm={block}
          onClose={() => setDialog(null)}
        />
      )}

      {lifecycleDialog && typeof dialog === 'object' && dialog && (
        <ReasonDialog
          title={`${lifecycleDialog.label} – ${d.sn}`}
          description={lifecycleDialog.description}
          confirmLabel={lifecycleDialog.confirm}
          danger={lifecycleDialog.danger}
          onConfirm={(reason) => runLifecycle(dialog.action, reason)}
          onClose={() => setDialog(null)}
        />
      )}

      {dialog === 'edit' && <TerminalEditDialog terminal={d} onClose={() => setDialog(null)} onSaved={(n) => (updated(n), setDialog(null))} />}
      {dialog === 'secrets' && <SecretsDialog terminal={d} onClose={() => setDialog(null)} onSaved={updated} />}
      {dialog === 'swap' && (
        <SwapDialog
          terminal={d}
          onClose={() => setDialog(null)}
          onSwapped={(n) => {
            setDialog(null)
            setNotice(`${n.sn} replaced ${d.sn}. ${d.sn} is now in repair or marked as damaged.`)
            navigate(`/terminals/${n.id}`)
          }}
        />
      )}

      {dialog === 'temp' && (
        <ReasonDialog
          title="Issue temporary password"
          description={
            <>
              <p>
                Before you continue, confirm that the caller owns terminal <strong className="mono">{d.sn}</strong>
                {d.merchant ? (
                  <>
                    {' '}
                    (merchant <strong>{d.merchant.name}</strong>, MID <span className="mono">{d.merchant.mid}</span>)
                  </>
                ) : null}
                .
              </p>
              <p>
                The password is shown once. The merchant taps “Check TMS” on the lock screen, signs in with it and must choose a new
                password. Any previous temporary password stops working.
              </p>
            </>
          }
          confirmLabel="Issue password"
          onConfirm={issue}
          onClose={() => setDialog(null)}
        />
      )}

      {issued && <IssuedDialog sn={d.sn} issued={issued} onClose={() => setIssued(null)} />}
    </div>
  )
}

function IssuedDialog({ sn, issued, onClose }: { sn: string; issued: IssuedTemporaryPassword; onClose: () => void }) {
  const [copied, setCopied] = useState(false)
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(issued.password)
      setCopied(true)
    } catch {
      setCopied(false)
    }
  }
  return (
    <Modal title={`Temporary password for ${sn}`} onClose={onClose}>
      <div className="stack">
        <div className="temp-password mono" aria-label="Temporary password">
          {issued.password}
        </div>
        <div className="actions start">
          <button onClick={copy}>{copied ? 'Copied' : 'Copy'}</button>
        </div>
        <div className="warning-box">
          This password is shown only once and is not stored. Read it to the merchant now. It expires on {fmtDate(issued.expiresAt)} if not
          used.
        </div>
        <div className="actions">
          <button className="primary" onClick={onClose}>
            {t('common.close')}
          </button>
        </div>
      </div>
    </Modal>
  )
}

function Table({ head, rows, empty }: { head: string[]; rows: string[][]; empty: string }) {
  if (rows.length === 0) return <p className="muted">{empty}</p>
  return (
    <div className="table-wrap">
      <table className="grid">
        <thead>
          <tr>
            {head.map((h) => (
              <th key={h}>{h}</th>
            ))}
          </tr>
        </thead>
        <tbody>
          {rows.map((r, i) => (
            <tr key={i}>
              {r.map((c, j) => (
                <td key={j}>{c}</td>
              ))}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}
