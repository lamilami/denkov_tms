import { useEffect, useState } from 'react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { api, errorText, query, type FleetRow, type Organization, type Page } from '../api'
import { useAuth } from '../auth'
import { ErrorBox, OnlineDot, Pager, StatusBadge } from '../components/Common'
import { dash, fmtAgo, fmtDate } from '../format'
import { t } from '../i18n'

const PAGE_SIZE = 50

const COLUMNS: { key: string; label: string; sortable?: boolean }[] = [
  { key: 'sn', label: 'Serial number', sortable: true },
  { key: 'merchant', label: 'Merchant', sortable: true },
  { key: 'organization', label: 'Organization', sortable: true },
  { key: 'status', label: 'Status' },
  { key: 'lastSeenAt', label: 'Last contact', sortable: true },
  { key: 'battery', label: 'Battery', sortable: true },
  { key: 'connection', label: 'Connection' },
  { key: 'txn', label: 'Last transaction' },
  { key: 'apkVersion', label: 'APK', sortable: true },
  { key: 'firmwareVersion', label: 'Firmware', sortable: true },
]

/** Heartbeat на парка: последният сигнал от всеки терминал при мърчант – кой мълчи, батерия, връзка, версии. */
export default function Heartbeat() {
  const { me } = useAuth()
  const navigate = useNavigate()
  const [params, setParams] = useSearchParams()
  const [data, setData] = useState<Page<FleetRow> | null>(null)
  const [orgs, setOrgs] = useState<Organization[]>([])
  const [error, setError] = useState<string | null>(null)
  const [search, setSearch] = useState(params.get('q') ?? '')
  const page = Number(params.get('page') ?? 0)
  const sort = params.get('sort') ?? 'lastSeenAt'
  const [sortKey, sortDir] = sort.split(',')

  const set = (changes: Record<string, string | null>, resetPage = true) => {
    const next = new URLSearchParams(params)
    for (const [k, v] of Object.entries(changes)) {
      if (v) next.set(k, v)
      else next.delete(k)
    }
    if (resetPage && !('page' in changes)) next.delete('page')
    setParams(next, { replace: true })
  }

  useEffect(() => {
    const h = setTimeout(() => {
      if ((params.get('q') ?? '') !== search) set({ q: search || null })
    }, 300)
    return () => clearTimeout(h)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [search])

  useEffect(() => {
    if (me?.role === 'ADMIN') api<Organization[]>('/organizations').then(setOrgs, () => setOrgs([]))
  }, [me?.role])

  const filters = {
    q: params.get('q'),
    connectivity: params.get('connectivity'),
    staleDays: params.get('staleDays'),
    lowBattery: params.get('lowBattery'),
    organizationId: params.get('organizationId'),
  }

  useEffect(() => {
    setError(null)
    api<Page<FleetRow>>('/monitoring/heartbeats' + query({ ...filters, page, size: PAGE_SIZE, sort })).then(setData, (e) => setError(errorText(e)))
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [params])

  const toggleSort = (key: string) => set({ sort: sortKey === key && sortDir !== 'desc' ? `${key},desc` : key })

  return (
    <div className="page">
      <header className="page-head">
        <h1>{t('nav.heartbeat')}</h1>
        {data && (
          <span className="muted">
            {data.total} terminal{data.total === 1 ? '' : 's'}
          </span>
        )}
        <a className="button-link" href={'/api/monitoring/heartbeats/export' + query({ ...filters, sort })} download>
          Export CSV
        </a>
      </header>
      <p className="muted">
        The last signal of every terminal at a merchant. A terminal is online when it called within 3 of its heartbeat intervals.
      </p>

      <div className="filters">
        <input className="search" placeholder="Search SN, TID, MID or merchant" value={search} onChange={(e) => setSearch(e.target.value)} />
        <label className="select">
          <span>Connection</span>
          <select value={params.get('connectivity') ?? ''} onChange={(e) => set({ connectivity: e.target.value || null })}>
            <option value="">{t('common.all')}</option>
            <option value="ONLINE">Online</option>
            <option value="OFFLINE">Offline</option>
            <option value="NEVER">Never seen</option>
          </select>
        </label>
        <label className="select">
          <span>No contact for</span>
          <select value={params.get('staleDays') ?? ''} onChange={(e) => set({ staleDays: e.target.value || null })}>
            <option value="">Any</option>
            <option value="1">more than 1 day</option>
            <option value="7">more than 7 days</option>
            <option value="30">more than 30 days</option>
          </select>
        </label>
        <label className="check small filter-check">
          <input type="checkbox" checked={params.get('lowBattery') === 'true'} onChange={(e) => set({ lowBattery: e.target.checked ? 'true' : null })} /> Low
          battery only
        </label>
        {orgs.length > 1 && (
          <label className="select">
            <span>Organization</span>
            <select value={params.get('organizationId') ?? ''} onChange={(e) => set({ organizationId: e.target.value || null })}>
              <option value="">{t('common.all')}</option>
              {orgs.map((o) => (
                <option key={o.id} value={o.id}>
                  {o.name}
                </option>
              ))}
            </select>
          </label>
        )}
      </div>

      <ErrorBox error={error} />
      <div className="table-wrap">
        <table className="grid clickable">
          <thead>
            <tr>
              {COLUMNS.map((c) => (
                <th
                  key={c.key}
                  onClick={c.sortable ? () => toggleSort(c.key) : undefined}
                  className={`${sortKey === c.key ? 'sorted' : ''}${c.sortable ? '' : ' nosort'}`}
                >
                  {c.label}
                  {sortKey === c.key && <span className="sort-arrow">{sortDir === 'desc' ? '▼' : '▲'}</span>}
                </th>
              ))}
            </tr>
          </thead>
          <tbody>
            {data?.items.map((r) => (
              <tr key={r.id} onClick={() => navigate(`/terminals/${r.id}`)}>
                <td className="mono strong">{r.sn}</td>
                <td>{dash(r.merchant)}</td>
                <td>{r.organization}</td>
                <td>
                  <StatusBadge status={r.status} />
                </td>
                <td className="nowrap" title={`Last contact: ${fmtDate(r.lastSeenAt)} · heartbeat: ${fmtDate(r.heartbeatAt)}`}>
                  <OnlineDot online={r.online} /> {fmtAgo(r.lastSeenAt)}
                </td>
                <td className="nowrap">
                  <Battery level={r.battery} charging={r.charging} />
                </td>
                <td>{dash(r.commType)}</td>
                <td className="nowrap" title={r.lastStan ? `STAN ${r.lastStan}` : undefined}>
                  {r.lastTxnAt ? fmtAgo(r.lastTxnAt) : '—'}
                </td>
                <td className="mono">{dash(r.apkVersion)}</td>
                <td className="mono">{dash(r.firmwareVersion)}</td>
              </tr>
            ))}
            {data && data.items.length === 0 && (
              <tr>
                <td colSpan={COLUMNS.length} className="empty">
                  No terminals match the filters.
                </td>
              </tr>
            )}
          </tbody>
        </table>
      </div>
      {data && <Pager page={page} size={PAGE_SIZE} total={data.total} onPage={(p) => set({ page: p > 0 ? String(p) : null }, false)} />}
    </div>
  )
}

function Battery({ level, charging }: { level: number | null; charging: boolean | null }) {
  if (level === null) return <span className="muted">—</span>
  const low = level < 20 && !charging
  return (
    <span className={low ? 'battery-low' : ''} title={charging ? 'Charging' : low ? 'Low battery' : undefined}>
      {level} %{charging ? ' ⚡' : ''}
      {low ? ' · low' : ''}
    </span>
  )
}
