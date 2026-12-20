import { useEffect, useState } from 'react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { api, errorText, query, type MerchantRow, type Organization, type Page } from '../api'
import { useAuth } from '../auth'
import { ErrorBox, Pager } from '../components/Common'
import { MerchantDialog } from '../components/MerchantForms'
import { dash } from '../format'
import { t } from '../i18n'

const PAGE_SIZE = 50

export default function Merchants() {
  const { can, me } = useAuth()
  const navigate = useNavigate()
  const [params, setParams] = useSearchParams()
  const [data, setData] = useState<Page<MerchantRow> | null>(null)
  const [orgs, setOrgs] = useState<Organization[]>([])
  const [error, setError] = useState<string | null>(null)
  const [search, setSearch] = useState(params.get('q') ?? '')
  const [creating, setCreating] = useState(false)
  const page = Number(params.get('page') ?? 0)

  const set = (changes: Record<string, string | null>) => {
    const next = new URLSearchParams(params)
    for (const [k, v] of Object.entries(changes)) {
      if (v) next.set(k, v)
      else next.delete(k)
    }
    if (!('page' in changes)) next.delete('page')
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
    api<Organization[]>('/organizations').then(setOrgs, () => setOrgs([]))
  }, [])

  useEffect(() => {
    setError(null)
    api<Page<MerchantRow>>(
      '/merchants' + query({ q: params.get('q'), organizationId: params.get('organizationId'), page, size: PAGE_SIZE }),
    ).then(setData, (e) => setError(errorText(e)))
  }, [params, page])

  return (
    <div className="page">
      <header className="page-head">
        <h1>{t('nav.merchants')}</h1>
        {data && <span className="muted">{data.total} total</span>}
        <div className="actions">
          {can('IMPORTS') && <button onClick={() => navigate('/imports/new?type=MERCHANTS')}>Import CSV</button>}
          {can('MERCHANTS_MANAGE') && (
            <button className="primary" onClick={() => setCreating(true)}>
              New merchant
            </button>
          )}
        </div>
      </header>

      <div className="filters">
        <input className="search" placeholder="Search MID or name" value={search} onChange={(e) => setSearch(e.target.value)} />
        {me?.role === 'ADMIN' && orgs.length > 1 && (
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
              <th>MID</th>
              <th>Name</th>
              <th>Organization</th>
              <th>MCC</th>
              <th>Phone</th>
              <th className="num">Locations</th>
              <th className="num">Terminals</th>
            </tr>
          </thead>
          <tbody>
            {data?.items.map((m) => (
              <tr key={m.id} onClick={() => navigate(`/merchants/${m.id}`)}>
                <td className="mono strong">{m.mid}</td>
                <td>{m.name}</td>
                <td>{m.organization.name}</td>
                <td className="mono">{dash(m.mcc)}</td>
                <td>{dash(m.phone)}</td>
                <td className="num">{m.locations}</td>
                <td className="num">{m.terminals}</td>
              </tr>
            ))}
            {data && data.items.length === 0 && (
              <tr>
                <td colSpan={7} className="empty">
                  No merchants.
                </td>
              </tr>
            )}
          </tbody>
        </table>
      </div>
      {data && <Pager page={page} size={PAGE_SIZE} total={data.total} onPage={(p) => set({ page: p > 0 ? String(p) : null })} />}

      {creating && (
        <MerchantDialog orgs={orgs} onClose={() => setCreating(false)} onSaved={(m) => navigate(`/merchants/${m.id}`)} />
      )}
    </div>
  )
}
