import { useEffect, useState } from 'react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { api, errorText, query, type Organization, type Page, type TerminalRow } from '../api'
import { useAuth } from '../auth'
import { EnvBadge, ErrorBox, OnlineDot, Pager, StatusBadge } from '../components/Common'
import { NewTerminalDialog } from '../components/TerminalForms'
import { dash, fmtAgo, fmtDate } from '../format'
import { t } from '../i18n'
import { useModels } from '../models'
import { STATUS_LABELS, STATUSES } from '../terminalStatus'

const PAGE_SIZE = 50

const COLUMNS: { key: string; label: string }[] = [
  { key: 'sn', label: 'Serial number' },
  { key: 'tid', label: 'TID' },
  { key: 'mid', label: 'MID' },
  { key: 'merchant', label: 'Merchant' },
  { key: 'organization', label: 'Organization' },
  { key: 'processor', label: 'Processor' },
  { key: 'model', label: 'Model' },
  { key: 'status', label: 'Status' },
  { key: 'apkVersion', label: 'APK' },
  { key: 'firmwareVersion', label: 'Firmware' },
  { key: 'lastSeenAt', label: 'Last seen' },
]

export default function Terminals() {
  const { me, can } = useAuth()
  const [creating, setCreating] = useState(false)
  const navigate = useNavigate()
  const [params, setParams] = useSearchParams()
  const [data, setData] = useState<Page<TerminalRow> | null>(null)
  const [orgs, setOrgs] = useState<Organization[]>([])
  const [error, setError] = useState<string | null>(null)
  const [search, setSearch] = useState(params.get('q') ?? '')
  const models = useModels()

  const page = Number(params.get('page') ?? 0)
  const sort = params.get('sort') ?? 'sn'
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

  // Търсене с малко забавяне, за да не се праща заявка за всеки знак.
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

  useEffect(() => {
    let cancelled = false
    setError(null)
    api<Page<TerminalRow>>(
      '/terminals' +
        query({
          q: params.get('q'),
          status: params.get('status'),
          processor: params.get('processor'),
          connectivity: params.get('connectivity'),
          environment: params.get('environment'),
          model: params.get('model'),
          organizationId: params.get('organizationId'),
          page,
          size: PAGE_SIZE,
          sort,
        }),
    ).then(
      (d) => !cancelled && setData(d),
      (e) => !cancelled && setError(errorText(e)),
    )
    return () => {
      cancelled = true
    }
  }, [params, page, sort])

  const toggleSort = (key: string) => set({ sort: sortKey === key && sortDir !== 'desc' ? `${key},desc` : key })

  return (
    <div className="page">
      <header className="page-head">
        <h1>{t('nav.terminals')}</h1>
        {data && <span className="muted">{data.total} total</span>}
        <div className="actions">
          {can('IMPORTS') && <button onClick={() => navigate('/imports/new?type=TERMINALS_STOCK')}>Import CSV</button>}
          {can('TERMINALS_MANAGE') && (
            <button className="primary" onClick={() => setCreating(true)}>
              Add terminal
            </button>
          )}
        </div>
      </header>

      <div className="filters">
        <input
          className="search"
          placeholder="Search SN, TID, MID or merchant"
          value={search}
          onChange={(e) => setSearch(e.target.value)}
        />
        <Select
          label="Status"
          value={params.get('status')}
          options={STATUSES.map((s) => [s, STATUS_LABELS[s]])}
          onChange={(v) => set({ status: v })}
        />
        <Select
          label="Processor"
          value={params.get('processor')}
          options={[
            ['TSYS', 'TSYS'],
            ['FISERV', 'Fiserv'],
          ]}
          onChange={(v) => set({ processor: v })}
        />
        <Select
          label="Connectivity"
          value={params.get('connectivity')}
          options={[
            ['ONLINE', 'Online'],
            ['OFFLINE', 'Offline'],
          ]}
          onChange={(v) => set({ connectivity: v })}
        />
        <Select
          label="Environment"
          value={params.get('environment')}
          options={[
            ['PRODUCTION', 'Production'],
            ['DEVELOPMENT', 'Development'],
          ]}
          onChange={(v) => set({ environment: v })}
        />
        {models && models.length > 0 && (
          <Select label="Model" value={params.get('model')} options={models.map((m) => [m.name, m.name])} onChange={(v) => set({ model: v })} />
        )}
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
                <th key={c.key} onClick={() => toggleSort(c.key)} className={sortKey === c.key ? 'sorted' : ''}>
                  {c.label}
                  {sortKey === c.key && <span className="sort-arrow">{sortDir === 'desc' ? '▼' : '▲'}</span>}
                </th>
              ))}
            </tr>
          </thead>
          <tbody>
            {data?.items.map((r) => (
              <tr key={r.id} onClick={() => navigate(`/terminals/${r.id}`)}>
                <td className="mono strong nowrap">
                  {r.sn} <EnvBadge environment={r.environment} />
                </td>
                <td className="mono">{dash(r.tid)}</td>
                <td className="mono">{dash(r.mid)}</td>
                <td>{dash(r.merchant)}</td>
                <td>{r.organization}</td>
                <td>{dash(r.processor)}</td>
                <td>{dash(r.model)}</td>
                <td>
                  <StatusBadge status={r.status} />
                </td>
                <td className="mono">{dash(r.apkVersion)}</td>
                <td className="mono">{dash(r.firmwareVersion)}</td>
                <td title={fmtDate(r.lastSeenAt)} className="nowrap">
                  <OnlineDot online={r.online} /> {fmtAgo(r.lastSeenAt)}
                </td>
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
      {creating && <NewTerminalDialog onClose={() => setCreating(false)} onSaved={(d) => navigate(`/terminals/${d.id}`)} />}
    </div>
  )
}

function Select({
  label,
  value,
  options,
  onChange,
}: {
  label: string
  value: string | null
  options: [string, string][]
  onChange: (v: string | null) => void
}) {
  return (
    <label className="select">
      <span>{label}</span>
      <select value={value ?? ''} onChange={(e) => onChange(e.target.value || null)}>
        <option value="">{t('common.all')}</option>
        {options.map(([v, l]) => (
          <option key={v} value={v}>
            {l}
          </option>
        ))}
      </select>
    </label>
  )
}
