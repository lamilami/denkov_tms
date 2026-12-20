import { useEffect, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { api, errorText, query, type ImportJob, type ImportStatus, type ImportType, type Page } from '../api'
import { ErrorBox, Pager } from '../components/Common'
import { fmtDate } from '../format'

const PAGE_SIZE = 50

export const IMPORT_TYPE_LABELS: Record<ImportType, string> = {
  MERCHANTS: 'Merchants and locations',
  TERMINALS_STOCK: 'Terminals into stock',
  TERMINALS_ASSIGN: 'Assign terminals to merchants',
}

export const IMPORT_STATUS: Record<ImportStatus, { label: string; cls: string }> = {
  VALIDATED: { label: 'Checked – waiting', cls: 'badge-in_stock' },
  APPLYING: { label: 'Importing…', cls: 'badge-in_repair' },
  APPLIED: { label: 'Imported', cls: 'badge-active' },
  CANCELLED: { label: 'Cancelled', cls: 'badge-retired' },
  EXPIRED: { label: 'Expired', cls: 'badge-retired' },
}

export function ImportStatusBadge({ status }: { status: ImportStatus }) {
  const s = IMPORT_STATUS[status]
  return <span className={`badge ${s.cls}`}>{s.label}</span>
}

export default function Imports() {
  const navigate = useNavigate()
  const [page, setPage] = useState(0)
  const [data, setData] = useState<Page<ImportJob> | null>(null)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    api<Page<ImportJob>>('/imports' + query({ page, size: PAGE_SIZE })).then(setData, (e) => setError(errorText(e)))
  }, [page])

  return (
    <div className="page">
      <header className="page-head">
        <h1>Imports</h1>
        {data && <span className="muted">{data.total} total</span>}
        <button className="primary" onClick={() => navigate('/imports/new')}>
          New import
        </button>
      </header>
      <p className="muted">
        Every CSV import is kept here: the file (with processor secrets hidden), what happened to each row, and a CSV of the rows with
        errors to fix and upload again.
      </p>
      <ErrorBox error={error} />
      <div className="table-wrap">
        <table className="grid clickable">
          <thead>
            <tr>
              <th>#</th>
              <th>Uploaded</th>
              <th>Type</th>
              <th>File</th>
              <th>Organization</th>
              <th>By</th>
              <th className="num">Rows</th>
              <th className="num">Errors</th>
              <th className="num">Imported</th>
              <th>Status</th>
            </tr>
          </thead>
          <tbody>
            {data?.items.map((j) => (
              <tr key={j.id} onClick={() => navigate(`/imports/${j.id}`)}>
                <td className="mono">{j.id}</td>
                <td className="nowrap">{fmtDate(j.createdAt)}</td>
                <td>{IMPORT_TYPE_LABELS[j.type]}</td>
                <td className="mono">{j.fileName}</td>
                <td>{j.organization.name}</td>
                <td>{j.createdBy}</td>
                <td className="num">{j.total}</td>
                <td className="num">{j.errors || '—'}</td>
                <td className="num">{j.status === 'APPLIED' ? `${j.applied}${j.failed ? ` (+${j.failed} failed)` : ''}` : '—'}</td>
                <td>
                  <ImportStatusBadge status={j.status} />
                </td>
              </tr>
            ))}
            {data && data.items.length === 0 && (
              <tr>
                <td colSpan={10} className="empty">
                  No imports yet.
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
