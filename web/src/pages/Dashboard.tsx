import { useCallback, useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import { api, errorText, type MonitoringSummary } from '../api'
import { useAuth } from '../auth'
import { ErrorBox } from '../components/Common'
import { fmtDate } from '../format'
import { t } from '../i18n'

type Tone = 'good' | 'warning' | 'critical' | 'neutral'

/** Табло (F8): състоянието на парка с един поглед; всяка плочка води към филтрирания списък. */
export default function Dashboard() {
  const { can } = useAuth()
  const [s, setS] = useState<MonitoringSummary | null>(null)
  const [error, setError] = useState<string | null>(null)

  const load = useCallback(() => {
    api<MonitoringSummary>('/monitoring/summary').then(
      (d) => (setS(d), setError(null)),
      (e) => setError(errorText(e)),
    )
  }, [])

  useEffect(() => {
    load()
    const h = setInterval(load, 60_000)
    return () => clearInterval(h)
  }, [load])

  if (!s) return <div className="page">{error ? <ErrorBox error={error} /> : <p className="muted">{t('common.loading')}</p>}</div>

  const active = s.byStatus.ACTIVE ?? 0
  const updates = can('UPDATES_VIEW')

  return (
    <div className="page">
      <header className="page-head">
        <h1>{t('nav.dashboard')}</h1>
        <span className="muted small">Updated {fmtDate(s.generatedAt)} · refreshes every minute</span>
        <button onClick={load}>Refresh</button>
      </header>
      <ErrorBox error={error} />

      <section>
        <h2 className="section-title">Terminals at merchants</h2>
        <div className="tile-row">
          <Tile label="Active terminals" value={active} to="/terminals?status=ACTIVE" sub={delta(s.newTerminalsThisWeek, s.newTerminalsLastWeek, 'new terminals')} />
          <Tile label="Online" value={s.online} tone="good" to="/heartbeat?connectivity=ONLINE" sub={pct(s.online, active)} />
          <Tile label="Offline" value={s.offline} tone={s.offline ? 'critical' : 'neutral'} to="/heartbeat?connectivity=OFFLINE" sub="seen, but not in the last 3 heartbeat intervals" />
          <Tile label="Never seen" value={s.neverSeen} to="/heartbeat?connectivity=NEVER" sub="active, but no contact yet" />
          <Tile label="No contact > 7 days" value={s.noContact7d} tone={s.noContact7d ? 'warning' : 'neutral'} to="/heartbeat?staleDays=7" sub={`${s.noContact24h} for more than 24 hours`} />
          <Tile label="Low battery" value={s.lowBattery} tone={s.lowBattery ? 'warning' : 'neutral'} to="/heartbeat?lowBattery=true" sub="below 20 %, not charging" />
        </div>
      </section>

      <section>
        <h2 className="section-title">All terminals by status</h2>
        <div className="tile-row">
          <Tile label="In stock" value={s.byStatus.IN_STOCK ?? 0} to="/terminals?status=IN_STOCK" small />
          <Tile label="Active" value={active} to="/terminals?status=ACTIVE" small />
          <Tile label="Blocked" value={s.byStatus.BLOCKED ?? 0} to="/terminals?status=BLOCKED" small />
          <Tile label="In repair" value={s.byStatus.IN_REPAIR ?? 0} to="/terminals?status=IN_REPAIR" small />
          <Tile label="Damaged" value={s.byStatus.DAMAGED ?? 0} to="/terminals?status=DAMAGED" small />
          <Tile label="Retired" value={s.byStatus.RETIRED ?? 0} to="/terminals?status=RETIRED" small />
        </div>
      </section>

      <div className="cards">
        <section className="card">
          <h2>APK versions</h2>
          <p className="muted small">Active terminals by the APK version they reported</p>
          <Ranked rows={s.apkVersions} total={active} />
        </section>
        <section className="card">
          <h2>Firmware versions</h2>
          <p className="muted small">Active terminals by the firmware version they reported</p>
          <Ranked rows={s.firmwareVersions} total={active} />
        </section>
      </div>

      <section>
        <h2 className="section-title">Updates, keys and passwords</h2>
        <div className="tile-row">
          <Tile label="Updates succeeded" value={s.updatesSucceeded7d} tone="good" to={updates ? '/campaigns' : undefined} sub="last 7 days" small />
          <Tile label="Updates failed" value={s.updatesFailed7d} tone={s.updatesFailed7d ? 'critical' : 'neutral'} to={updates ? '/campaigns' : undefined} sub="last 7 days" small />
          <Tile label="Updates in progress" value={s.updatesInProgress} to={updates ? '/campaigns' : undefined} sub={`${s.activeCampaigns} active campaign(s)`} small />
          <Tile label="Key loading pending" value={s.rklPending} sub="remote key loading (RKL)" small />
          <Tile label="Key loading failed" value={s.rklFailed30d} tone={s.rklFailed30d ? 'critical' : 'neutral'} sub="last 30 days" small />
          <Tile label="Temporary App Lock passwords" value={s.appLockTemporary} sub="waiting for the merchant to change them" small />
        </div>
      </section>

      <p className="muted small">
        New merchants: {s.newMerchantsThisWeek} this week ({s.newMerchantsLastWeek} last week).
      </p>
    </div>
  )
}

function Tile({ label, value, sub, tone = 'neutral', to, small }: { label: string; value: number; sub?: string; tone?: Tone; to?: string; small?: boolean }) {
  const body = (
    <>
      <span className="tile-label">
        {tone !== 'neutral' && <span className={`tone-dot tone-${tone}`} aria-hidden />}
        {label}
      </span>
      <span className={`tile-value${small ? ' tile-value-small' : ''}`}>{value.toLocaleString()}</span>
      {sub && <span className="tile-sub">{sub}</span>}
    </>
  )
  return to ? (
    <Link to={to} className="tile tile-link">
      {body}
    </Link>
  ) : (
    <div className="tile">{body}</div>
  )
}

/** Подредени хоризонтални ленти, един цвят; дял от активните терминали. */
function Ranked({ rows, total }: { rows: { label: string; count: number }[]; total: number }) {
  if (rows.length === 0 || total === 0) return <p className="muted">No data yet.</p>
  return (
    <div className="ranked">
      {rows.map((r) => {
        const share = r.count / total
        return (
          <div className="ranked-row" key={r.label} title={`${r.label}: ${r.count} terminal(s), ${(share * 100).toFixed(1)} %`}>
            <span className={`ranked-label mono${r.label === 'unknown' ? ' muted' : ''}`}>{r.label === 'unknown' ? 'not reported' : r.label}</span>
            <span className="ranked-track">
              <span className="ranked-bar" style={{ width: `${Math.max(share * 100, 1)}%` }} />
            </span>
            <span className="ranked-value">
              {r.count.toLocaleString()} <span className="muted">({Math.round(share * 100)} %)</span>
            </span>
          </div>
        )
      })}
    </div>
  )
}

function pct(part: number, whole: number) {
  return whole ? `${Math.round((part / whole) * 100)} % of active` : undefined
}

function delta(now: number, before: number, what: string) {
  const d = now - before
  return `${now} ${what} this week (${d === 0 ? 'same as' : d > 0 ? `${d} more than` : `${-d} fewer than`} last week)`
}
