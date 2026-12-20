import { Fragment, useEffect, useState } from 'react'
import { api, errorText, query, type AuditRow, type Page } from '../api'
import { ErrorBox, Pager } from '../components/Common'
import { dash, fmtDate } from '../format'
import { t } from '../i18n'

const PAGE_SIZE = 50

const ACTIONS = [
  'LOGIN',
  'LOGIN_FAILED',
  'LOGIN_LOCKED',
  'LOGOUT',
  'PASSWORD_CHANGED',
  'TOTP_ENROLLED',
  'USER_CREATE',
  'USER_UPDATE',
  'USER_PASSWORD_RESET',
  'USER_TOTP_RESET',
  'USER_UNLOCK',
  'TERMINAL_CREATE',
  'TERMINAL_UPDATE',
  'TERMINAL_SECRET_SET',
  'TERMINAL_SECRET_CLEAR',
  'TERMINAL_BLOCK',
  'TERMINAL_UNBLOCK',
  'TERMINAL_SWAP',
  'TERMINAL_RETURN_TO_STOCK',
  'TERMINAL_SEND_TO_REPAIR',
  'TERMINAL_REPAIRED',
  'TERMINAL_MARK_DAMAGED',
  'TERMINAL_RESTORE',
  'TERMINAL_RETIRE',
  'APP_LOCK_TEMP_PASSWORD',
  'APP_LOCK_TEMP_EXPIRED',
  'MERCHANT_CREATE',
  'MERCHANT_UPDATE',
  'LOCATION_CREATE',
  'LOCATION_UPDATE',
  'TERMINAL_LINK',
  'TERMINAL_UNLINK',
  'PROFILE_CREATE',
  'PROFILE_UPDATE',
  'PROFILE_COPY',
  'IMPORT_CHECK',
  'IMPORT_APPLY',
  'IMPORT_CANCEL',
]

export default function Audit() {
  const [filters, setFilters] = useState({ action: '', entityType: '', entityId: '', username: '' })
  const [applied, setApplied] = useState(filters)
  const [page, setPage] = useState(0)
  const [data, setData] = useState<Page<AuditRow> | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [open, setOpen] = useState<number | null>(null)

  useEffect(() => {
    setError(null)
    api<Page<AuditRow>>('/audit' + query({ ...applied, page, size: PAGE_SIZE })).then(setData, (e) => setError(errorText(e)))
  }, [applied, page])

  const apply = (e: React.FormEvent) => {
    e.preventDefault()
    setPage(0)
    setApplied(filters)
  }

  return (
    <div className="page">
      <header className="page-head">
        <h1>{t('nav.audit')}</h1>
        {data && <span className="muted">{data.total} entries</span>}
      </header>
      <form className="filters" onSubmit={apply}>
        <label className="select">
          <span>Action</span>
          <select value={filters.action} onChange={(e) => setFilters({ ...filters, action: e.target.value })}>
            <option value="">{t('common.all')}</option>
            {ACTIONS.map((a) => (
              <option key={a}>{a}</option>
            ))}
          </select>
        </label>
        <label className="select">
          <span>Entity</span>
          <select value={filters.entityType} onChange={(e) => setFilters({ ...filters, entityType: e.target.value })}>
            <option value="">{t('common.all')}</option>
            <option>TERMINAL</option>
            <option>MERCHANT</option>
            <option>LOCATION</option>
            <option>PROFILE</option>
            <option>IMPORT</option>
            <option>USER</option>
          </select>
        </label>
        <input placeholder="Entity ID" value={filters.entityId} onChange={(e) => setFilters({ ...filters, entityId: e.target.value })} />
        <input placeholder="Username" value={filters.username} onChange={(e) => setFilters({ ...filters, username: e.target.value })} />
        <button type="submit">Apply</button>
      </form>
      <ErrorBox error={error} />
      <div className="table-wrap">
        <table className="grid">
          <thead>
            <tr>
              <th>Time</th>
              <th>User</th>
              <th>Organization</th>
              <th>Action</th>
              <th>Entity</th>
              <th>Reason</th>
              <th>IP</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {data?.items.map((a) => (
              <Fragment key={a.id}>
                <tr>
                  <td className="nowrap">{fmtDate(a.at)}</td>
                  <td>{a.username ?? <span className="muted">system</span>}</td>
                  <td>{dash(a.organization)}</td>
                  <td>
                    <code>{a.action}</code>
                  </td>
                  <td>
                    {a.entityType}
                    {a.entityId ? ` #${a.entityId}` : ''}
                  </td>
                  <td>{dash(a.reason)}</td>
                  <td className="mono">{dash(a.sourceIp)}</td>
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
                    <td colSpan={8}>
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
            {data && data.items.length === 0 && (
              <tr>
                <td colSpan={8} className="empty">
                  No entries.
                </td>
              </tr>
            )}
          </tbody>
        </table>
      </div>
      {data && <Pager page={page} size={PAGE_SIZE} total={data.total} onPage={setPage} />}
    </div>
  )
}
