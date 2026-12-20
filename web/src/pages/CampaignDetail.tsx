import { useCallback, useEffect, useState } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { api, errorText, type Campaign, type CampaignTerminal, type CampaignTerminalState } from '../api'
import { useAuth } from '../auth'
import { EnvBadge, ErrorBox, KeyValues } from '../components/Common'
import { dash, fmtAgo, fmtDate } from '../format'
import { t } from '../i18n'
import { CAMPAIGN_STATUS, Progress, ProgressLegend } from './Campaigns'

const STATE: Record<CampaignTerminalState, { label: string; cls: string }> = {
  WAITING: { label: 'Waiting', cls: 'badge-retired' },
  UP_TO_DATE: { label: 'Up to date', cls: 'badge-active' },
  OFFERED: { label: 'Offered', cls: 'badge-in_stock' },
  DOWNLOADED: { label: 'Downloaded', cls: 'badge-in_stock' },
  SUCC: { label: 'Succeeded', cls: 'badge-active' },
  FAIL: { label: 'Failed', cls: 'badge-blocked' },
}

export default function CampaignDetail() {
  const { id } = useParams()
  const { can } = useAuth()
  const navigate = useNavigate()
  const manage = can('UPDATES_MANAGE')
  const [c, setC] = useState<Campaign | null>(null)
  const [terminals, setTerminals] = useState<CampaignTerminal[] | null>(null)
  const [state, setState] = useState<CampaignTerminalState | ''>('')
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  const load = useCallback(() => {
    api<Campaign>(`/campaigns/${id}`).then(setC, (e) => setError(errorText(e)))
    api<CampaignTerminal[]>(`/campaigns/${id}/terminals`).then(setTerminals, () => setTerminals([]))
  }, [id])
  useEffect(load, [load])

  if (error && !c) {
    return (
      <div className="page">
        <Link to="/campaigns" className="back">
          ‹ {t('nav.campaigns')}
        </Link>
        <ErrorBox error={error} />
      </div>
    )
  }
  if (!c) return <div className="page muted">{t('common.loading')}</div>

  const act = async (action: string) => {
    setBusy(true)
    setError(null)
    try {
      setC(await api<Campaign>(`/campaigns/${c.id}/action`, 'POST', { action }))
      load()
    } catch (e) {
      setError(errorText(e))
    } finally {
      setBusy(false)
    }
  }

  const retry = async () => {
    setBusy(true)
    try {
      const n = await api<Campaign>(`/campaigns/${c.id}/retry-failed`, 'POST')
      navigate(`/campaigns/${n.id}`)
    } catch (e) {
      setError(errorText(e))
      setBusy(false)
    }
  }

  const k = c.counts
  const shown = (terminals ?? []).filter((r) => !state || r.state === state)
  const counts: [CampaignTerminalState, number][] = [
    ['WAITING', k.waiting],
    ['OFFERED', k.offered],
    ['DOWNLOADED', k.downloaded],
    ['SUCC', k.succeeded],
    ['FAIL', k.failed],
    ['UP_TO_DATE', k.upToDate],
  ]

  return (
    <div className="page">
      <Link to="/campaigns" className="back">
        ‹ {t('nav.campaigns')}
      </Link>
      <header className="page-head">
        <div>
          <h1>{c.name}</h1>
          <div className="subtitle">
            <span className={`badge ${CAMPAIGN_STATUS[c.status].cls}`}>{CAMPAIGN_STATUS[c.status].label}</span>
            <span className="mono">
              {c.file.appIdentifier} {c.file.version}
            </span>
            <EnvBadge environment={c.file.environment} />
          </div>
        </div>
        {manage && (
          <div className="actions">
            {c.status === 'DRAFT' && (
              <button className="primary" disabled={busy} onClick={() => void act('START')}>
                Start
              </button>
            )}
            {c.status === 'ACTIVE' && (
              <button disabled={busy} onClick={() => void act('PAUSE')}>
                Pause
              </button>
            )}
            {c.status === 'PAUSED' && (
              <button className="primary" disabled={busy} onClick={() => void act('RESUME')}>
                Resume
              </button>
            )}
            {k.failed > 0 && (
              <button disabled={busy} onClick={() => void retry()}>
                Retry {k.failed} failed
              </button>
            )}
            {(c.status === 'ACTIVE' || c.status === 'PAUSED') && (
              <button disabled={busy} onClick={() => void act('COMPLETE')}>
                Complete
              </button>
            )}
            {['DRAFT', 'ACTIVE', 'PAUSED'].includes(c.status) && (
              <button className="danger" disabled={busy} onClick={() => window.confirm(`Cancel “${c.name}”? Terminals stop getting the file.`) && void act('CANCEL')}>
                Cancel
              </button>
            )}
          </div>
        )}
      </header>
      <ErrorBox error={error} />

      <section className="card stack">
        <h2>Progress</h2>
        <Progress c={k} />
        <ProgressLegend />
        <div className="state-chips">
          <button className={state === '' ? 'on' : ''} onClick={() => setState('')}>
            All {k.targeted}
          </button>
          {counts.map(([s, n]) => (
            <button key={s} className={state === s ? 'on' : ''} onClick={() => setState(s)} disabled={n === 0}>
              {STATE[s].label} {n}
            </button>
          ))}
        </div>
      </section>

      <section className="card">
        <h2>Details</h2>
        <KeyValues
          rows={[
            ['File', `${c.file.appIdentifier} ${c.file.version}${c.file.models.length ? ` (only ${c.file.models.join(', ')})` : ''}`],
            ['Terminals', c.targetSummary],
            ['Install order', String(c.priority)],
            ['Start', fmtDate(c.startsAt)],
            ['Created', `${fmtDate(c.createdAt)}${c.createdBy ? ` by ${c.createdBy}` : ''}`],
            ['Finished', c.finishedAt ? fmtDate(c.finishedAt) : null],
            ['Notes', c.notes],
          ]}
        />
      </section>

      <section className="card">
        <h2>Terminals</h2>
        {terminals === null ? (
          <p className="muted">{t('common.loading')}</p>
        ) : shown.length === 0 ? (
          <p className="muted">No terminals.</p>
        ) : (
          <div className="table-wrap">
            <table className="grid clickable">
              <thead>
                <tr>
                  <th>Serial number</th>
                  <th>Merchant</th>
                  <th>Organization</th>
                  <th>Model</th>
                  <th>Reported version</th>
                  <th>State</th>
                  <th>Since</th>
                  <th>Details</th>
                  <th>Last contact</th>
                </tr>
              </thead>
              <tbody>
                {shown.slice(0, 500).map((r) => (
                  <tr key={r.id} onClick={() => navigate(`/terminals/${r.id}`)}>
                    <td className="mono strong">{r.sn}</td>
                    <td>{dash(r.merchant)}</td>
                    <td>{r.organization}</td>
                    <td>{dash(r.model)}</td>
                    <td className="mono">{dash(r.reportedVersion)}</td>
                    <td>
                      <span className={`badge ${STATE[r.state].cls}`}>{STATE[r.state].label}</span>
                    </td>
                    <td className="nowrap">{r.finishedAt ? fmtDate(r.finishedAt) : r.offeredAt ? fmtDate(r.offeredAt) : '—'}</td>
                    <td>{dash(r.description)}</td>
                    <td className="nowrap">{fmtAgo(r.lastSeenAt)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
        {shown.length > 500 && <p className="muted small">Showing the first 500 of {shown.length}.</p>}
      </section>
    </div>
  )
}
