import { useCallback, useEffect, useState } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { api, errorText, query, type LinkedTerminal, type Location, type Merchant } from '../api'
import { useAuth } from '../auth'
import { ErrorBox, KeyValues, OnlineDot, StatusBadge } from '../components/Common'
import { LocationDialog, MerchantDialog } from '../components/MerchantForms'
import Modal from '../components/Modal'
import { dash, fmtAgo, fmtDate } from '../format'
import { t } from '../i18n'

type Dialog =
  | null
  | { kind: 'edit' }
  | { kind: 'location'; location?: Location }
  | { kind: 'link'; location: Location }
  | { kind: 'unlink'; location: Location; terminal: LinkedTerminal }

export default function MerchantDetailPage() {
  const { id } = useParams()
  const { can } = useAuth()
  const navigate = useNavigate()
  const [m, setM] = useState<Merchant | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [dialog, setDialog] = useState<Dialog>(null)
  const manage = can('MERCHANTS_MANAGE')

  const load = useCallback(() => {
    api<Merchant>(`/merchants/${id}`).then(setM, (e) => setError(errorText(e)))
  }, [id])
  useEffect(load, [load])

  const saved = (next: Merchant) => {
    setM(next)
    setDialog(null)
  }

  if (error && !m) {
    return (
      <div className="page">
        <Link to="/merchants" className="back">
          ‹ {t('nav.merchants')}
        </Link>
        <ErrorBox error={error} />
      </div>
    )
  }
  if (!m) return <div className="page muted">{t('common.loading')}</div>

  const terminalCount = m.locations.reduce((n, l) => n + l.terminals.length, 0)
  // Един обект: локацията не се показва – адресът е в картата на мърчанта, терминалите – директно под нея.
  const single = m.locations.length === 1

  return (
    <div className="page">
      <Link to="/merchants" className="back">
        ‹ {t('nav.merchants')}
      </Link>
      <header className="page-head">
        <div>
          <h1>{m.name}</h1>
          <div className="subtitle">
            <span className="mono">MID {m.mid}</span>
            <span>
              {m.organization.name}
              {single ? '' : ` · ${m.locations.length} locations`} · {terminalCount} terminal
              {terminalCount === 1 ? '' : 's'}
            </span>
          </div>
        </div>
        <div className="actions">
          {manage && <button onClick={() => setDialog({ kind: 'edit' })}>Edit merchant</button>}
          {manage && (
            <button className={single ? '' : 'primary'} onClick={() => setDialog({ kind: 'location' })}>
              {single ? 'Add another location' : 'Add location'}
            </button>
          )}
          {manage && single && (
            <button className="primary" onClick={() => setDialog({ kind: 'link', location: m.locations[0] })}>
              Link terminals
            </button>
          )}
        </div>
      </header>

      <ErrorBox error={error} />

      <section className="card">
        <h2>Merchant</h2>
        <div className="kv-columns">
          <KeyValues
            rows={[
              ['MID', <span className="mono">{m.mid}</span>],
              ['Name', m.name],
              ['Phone', m.phone],
              ['MCC', m.mcc && <span className="mono">{m.mcc}</span>],
            ]}
          />
          <KeyValues
            rows={[
              ['Currency code', m.currencyCode],
              ['Country code', m.countryCode],
              ['Merchant type', m.merchantType],
              ['QSR limit', m.qsrLimit != null ? m.qsrLimit.toFixed(2) : null],
            ]}
          />
          <KeyValues
            rows={[
              ['Organization', m.organization.name],
              ['Created', fmtDate(m.createdAt)],
              ['Updated', fmtDate(m.updatedAt)],
            ]}
          />
          {single && (
            <KeyValues
              rows={[
                ['Address', addressLine(m.locations[0])],
                ['Time zone', m.locations[0].timezone],
                ['Receipt', [m.locations[0].receiptLine1, m.locations[0].receiptLine2].filter(Boolean).join(' / ')],
              ]}
            />
          )}
        </div>
        {m.notes && <p className="notes">{m.notes}</p>}
      </section>

      {m.locations.length === 0 && (
        <section className="card">
          <p className="muted">
            No locations yet. A location holds the receipt address and the terminals.{' '}
            {manage && (
              <button className="link" onClick={() => setDialog({ kind: 'location' })}>
                Add the first location
              </button>
            )}
          </p>
        </section>
      )}

      {m.locations.map((l) => (
        <section className="card" key={l.id}>
          {single ? (
            <h2>Terminals</h2>
          ) : (
            <div className="card-head">
              <div>
                <h2>{l.name}</h2>
                <p className="muted small">
                  {addressLine(l) || 'No address'}
                  {l.timezone ? ` · ${l.timezone}` : ''}
                </p>
                {(l.receiptLine1 || l.receiptLine2) && (
                  <p className="muted small">Receipt: {[l.receiptLine1, l.receiptLine2].filter(Boolean).join(' / ')}</p>
                )}
              </div>
              {manage && (
                <div className="actions">
                  <button onClick={() => setDialog({ kind: 'location', location: l })}>Edit</button>
                  <button className="primary" onClick={() => setDialog({ kind: 'link', location: l })}>
                    Link terminals
                  </button>
                </div>
              )}
            </div>
          )}
          {l.terminals.length === 0 ? (
            <p className="muted">{single ? 'No terminals yet – use Link terminals to give terminals from stock to this merchant.' : 'No terminals at this location.'}</p>
          ) : (
            <div className="table-wrap">
              <table className="grid clickable">
                <thead>
                  <tr>
                    <th>Serial number</th>
                    <th>TID</th>
                    <th>Model</th>
                    <th>Processor</th>
                    <th>Status</th>
                    <th>Last seen</th>
                    {manage && <th />}
                  </tr>
                </thead>
                <tbody>
                  {l.terminals.map((tm) => (
                    <tr key={tm.id} onClick={() => navigate(`/terminals/${tm.id}`)}>
                      <td className="mono strong">{tm.sn}</td>
                      <td className="mono">{dash(tm.tid)}</td>
                      <td>{dash(tm.model)}</td>
                      <td>{dash(tm.processor)}</td>
                      <td>
                        <StatusBadge status={tm.status} />
                      </td>
                      <td className="nowrap" title={fmtDate(tm.lastSeenAt)}>
                        <OnlineDot online={tm.online} /> {fmtAgo(tm.lastSeenAt)}
                      </td>
                      {manage && (
                        <td className="row-actions">
                          <button
                            className="link"
                            onClick={(e) => {
                              e.stopPropagation()
                              setDialog({ kind: 'unlink', location: l, terminal: tm })
                            }}
                          >
                            Unlink
                          </button>
                        </td>
                      )}
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </section>
      ))}

      {dialog?.kind === 'edit' && <MerchantDialog merchant={m} orgs={[]} onClose={() => setDialog(null)} onSaved={saved} />}
      {dialog?.kind === 'location' && (
        <LocationDialog merchantId={m.id} location={dialog.location} onClose={() => setDialog(null)} onSaved={saved} />
      )}
      {dialog?.kind === 'link' && (
        <LinkDialog merchant={m} location={dialog.location} onClose={() => setDialog(null)} onSaved={saved} />
      )}
      {dialog?.kind === 'unlink' && (
        <UnlinkDialog location={dialog.location} terminal={dialog.terminal} onClose={() => setDialog(null)} onSaved={saved} />
      )}
    </div>
  )
}

function addressLine(l: Location): string {
  return [l.address, l.city, l.state, l.postalCode].filter(Boolean).join(', ')
}

function LinkDialog({
  merchant,
  location,
  onClose,
  onSaved,
}: {
  merchant: Merchant
  location: Location
  onClose: () => void
  onSaved: (m: Merchant) => void
}) {
  const [q, setQ] = useState('')
  const [items, setItems] = useState<LinkedTerminal[] | null>(null)
  const [selected, setSelected] = useState<Set<number>>(new Set())
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  useEffect(() => {
    const h = setTimeout(() => {
      api<LinkedTerminal[]>(`/merchants/${merchant.id}/linkable-terminals` + query({ q })).then(setItems, (e) => setError(errorText(e)))
    }, 250)
    return () => clearTimeout(h)
  }, [merchant.id, q])

  const toggle = (id: number) => {
    const next = new Set(selected)
    if (next.has(id)) next.delete(id)
    else next.add(id)
    setSelected(next)
  }

  const submit = async () => {
    setBusy(true)
    setError(null)
    try {
      onSaved(await api<Merchant>(`/locations/${location.id}/terminals`, 'POST', { terminalIds: [...selected] }))
    } catch (err) {
      setError(errorText(err))
      setBusy(false)
    }
  }

  return (
    <Modal title={`Link terminals to ${location.name}`} onClose={onClose} wide>
      <div className="stack">
        <p className="muted">
          Terminals of {merchant.organization.name} in stock (or not linked to any location). A terminal from stock becomes active and
          receives this merchant's data at its next check. Set its TID and processor settings first (terminal page → Edit).
        </p>
        <input placeholder="Search SN or TID" value={q} onChange={(e) => setQ(e.target.value)} autoFocus />
        <div className="pick-list">
          {items === null && <p className="muted">{t('common.loading')}</p>}
          {items?.length === 0 && <p className="muted">No unlinked terminals.</p>}
          {items?.map((tm) => (
            <label key={tm.id} className="pick">
              <input type="checkbox" checked={selected.has(tm.id)} onChange={() => toggle(tm.id)} />
              <span className="mono strong">{tm.sn}</span>
              <span className="mono muted">{dash(tm.tid)}</span>
              <span className="muted">
                {dash(tm.model)} · {dash(tm.processor)}
              </span>
              <StatusBadge status={tm.status} />
            </label>
          ))}
        </div>
        <ErrorBox error={error} />
        <div className="actions">
          <button onClick={onClose}>{t('common.cancel')}</button>
          <button className="primary" disabled={busy || selected.size === 0} onClick={() => void submit()}>
            Link {selected.size || ''} terminal{selected.size === 1 ? '' : 's'}
          </button>
        </div>
      </div>
    </Modal>
  )
}

function UnlinkDialog({
  location,
  terminal,
  onClose,
  onSaved,
}: {
  location: Location
  terminal: LinkedTerminal
  onClose: () => void
  onSaved: (m: Merchant) => void
}) {
  const [error, setError] = useState<string | null>(null)
  const submit = async () => {
    try {
      onSaved(await api<Merchant>(`/locations/${location.id}/terminals/${terminal.id}`, 'DELETE'))
    } catch (err) {
      setError(errorText(err))
    }
  }
  return (
    <Modal title={`Unlink ${terminal.sn}`} onClose={onClose}>
      <div className="stack">
        <div className="warning-box">
          Without a merchant the terminal stops receiving configuration (TMS answers “not assigned” at its next check). Link it to another
          location to restore it.
        </div>
        <ErrorBox error={error} />
        <div className="actions">
          <button onClick={onClose}>{t('common.cancel')}</button>
          <button className="danger" onClick={() => void submit()}>
            Unlink
          </button>
        </div>
      </div>
    </Modal>
  )
}
