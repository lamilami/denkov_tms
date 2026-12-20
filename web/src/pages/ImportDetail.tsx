import { useCallback, useEffect, useMemo, useState } from 'react'
import { Link, useParams } from 'react-router-dom'
import { api, errorText, type ImportJob, type ImportRowStatus } from '../api'
import { ErrorBox, KeyValues } from '../components/Common'
import { fmtDate } from '../format'
import { t } from '../i18n'
import { IMPORT_TYPE_LABELS, ImportStatusBadge } from './Imports'

const ROW_STATUS: Record<ImportRowStatus, { label: string; cls: string }> = {
  OK: { label: 'Ready', cls: 'badge-in_stock' },
  ERROR: { label: 'Error', cls: 'badge-blocked' },
  APPLIED: { label: 'Imported', cls: 'badge-active' },
  FAILED: { label: 'Failed', cls: 'badge-blocked' },
  SKIPPED: { label: 'Skipped', cls: 'badge-retired' },
}

const PAGE = 200

export default function ImportDetail() {
  const { id } = useParams()
  const [job, setJob] = useState<ImportJob | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [onlyProblems, setOnlyProblems] = useState(false)
  const [skip, setSkip] = useState(false)
  const [busy, setBusy] = useState(false)
  const [shown, setShown] = useState(PAGE)

  const load = useCallback(() => {
    api<ImportJob>(`/imports/${id}`).then(setJob, (e) => setError(errorText(e)))
  }, [id])
  useEffect(load, [load])

  const rows = useMemo(
    () => (job?.rows ?? []).filter((r) => !onlyProblems || r.status === 'ERROR' || r.status === 'FAILED' || r.status === 'SKIPPED'),
    [job, onlyProblems],
  )

  if (error && !job) {
    return (
      <div className="page">
        <Link to="/imports" className="back">
          ‹ Imports
        </Link>
        <ErrorBox error={error} />
      </div>
    )
  }
  if (!job) return <div className="page muted">{t('common.loading')}</div>

  const run = async (path: string, body?: unknown) => {
    setBusy(true)
    setError(null)
    try {
      setJob(await api<ImportJob>(`/imports/${job.id}/${path}`, 'POST', body))
    } catch (err) {
      setError(errorText(err))
    } finally {
      setBusy(false)
    }
  }

  const waiting = job.status === 'VALIDATED'
  const toImport = job.valid
  const problems = job.errors + job.failed

  return (
    <div className="page">
      <Link to="/imports" className="back">
        ‹ Imports
      </Link>
      <header className="page-head">
        <div>
          <h1>
            Import #{job.id} <span className="muted">· {IMPORT_TYPE_LABELS[job.type]}</span>
          </h1>
          <div className="subtitle">
            <ImportStatusBadge status={job.status} />
            <span className="mono">{job.fileName}</span>
          </div>
        </div>
        <div className="actions">
          <a className="button-link" href={`/api/imports/${job.id}/file`} download>
            Download file
          </a>
          {problems > 0 && (
            <a className="button-link" href={`/api/imports/${job.id}/errors`} download>
              Download rows with errors
            </a>
          )}
        </div>
      </header>

      <div className="stat-row">
        <Stat label="Rows" value={job.total} />
        <Stat label="Ready" value={job.valid} tone="ok" />
        <Stat label="With errors" value={job.errors} tone={job.errors ? 'bad' : undefined} />
        {job.status === 'APPLIED' && <Stat label="Imported" value={job.applied} tone="ok" />}
        {job.status === 'APPLIED' && job.failed > 0 && <Stat label="Failed" value={job.failed} tone="bad" />}
      </div>

      {waiting && (
        <section className="card stack">
          <h2>Import</h2>
          <p className="muted">
            The file was checked with the same rules as the portal – nothing is saved yet. Each row is applied on its own; the history of
            every terminal and merchant shows “CSV import #{job.id}”.
            {job.hasSecrets ? ' Processor secrets from the file are kept encrypted until then.' : ''} Unconfirmed imports expire after 24 hours.
          </p>
          {job.errors > 0 && (
            <label className="check">
              <input type="checkbox" checked={skip} onChange={(e) => setSkip(e.target.checked)} /> Skip the {job.errors} row(s) with errors
              (you can fix them and import them later)
            </label>
          )}
          <ErrorBox error={error} />
          <div className="actions start">
            <button
              className="primary"
              disabled={busy || toImport === 0 || (job.errors > 0 && !skip)}
              onClick={() => void run('apply', { skipErrors: skip })}
            >
              {busy ? 'Importing…' : `Import ${toImport} row${toImport === 1 ? '' : 's'}`}
            </button>
            <button disabled={busy} onClick={() => void run('cancel')}>
              Cancel import
            </button>
          </div>
        </section>
      )}

      <section className="card">
        <div className="card-head">
          <h2>Rows</h2>
          <label className="check small">
            <input type="checkbox" checked={onlyProblems} onChange={(e) => setOnlyProblems(e.target.checked)} /> Only rows with errors
          </label>
        </div>
        <div className="table-wrap">
          <table className="grid">
            <thead>
              <tr>
                <th className="num">Line</th>
                <th>Status</th>
                <th>Item</th>
                <th>{waiting ? 'What will happen' : 'Result'}</th>
              </tr>
            </thead>
            <tbody>
              {rows.slice(0, shown).map((r) => (
                <tr key={r.line}>
                  <td className="num mono">{r.line}</td>
                  <td>
                    <span className={`badge ${ROW_STATUS[r.status].cls}`}>{ROW_STATUS[r.status].label}</span>
                  </td>
                  <td className="mono">{r.item ?? '—'}</td>
                  <td>
                    {r.message ? <span className="error-text">{r.message}</span> : r.action}
                    {r.message && r.status !== 'ERROR' && r.action ? <div className="muted small">{r.action}</div> : null}
                  </td>
                </tr>
              ))}
              {rows.length === 0 && (
                <tr>
                  <td colSpan={4} className="empty">
                    No rows.
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>
        {rows.length > shown && (
          <div className="actions start">
            <button onClick={() => setShown(shown + PAGE)}>Show {Math.min(PAGE, rows.length - shown)} more</button>
          </div>
        )}
      </section>

      <section className="card">
        <h2>Details</h2>
        <KeyValues
          rows={[
            ['Type', IMPORT_TYPE_LABELS[job.type]],
            ['Organization', job.organization.name],
            ['Uploaded', `${fmtDate(job.createdAt)} by ${job.createdBy}`],
            ['Finished', job.finishedAt ? `${fmtDate(job.finishedAt)}${job.finishedBy ? ` by ${job.finishedBy}` : ''}` : null],
          ]}
        />
      </section>
    </div>
  )
}

function Stat({ label, value, tone }: { label: string; value: number; tone?: 'ok' | 'bad' }) {
  return (
    <div className={`stat${tone ? ` stat-${tone}` : ''}`}>
      <span className="stat-value">{value.toLocaleString()}</span>
      <span className="stat-label">{label}</span>
    </div>
  )
}
