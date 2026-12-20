import { useEffect, useState } from 'react'
import { Link, useNavigate, useSearchParams } from 'react-router-dom'
import { api, errorText, upload, type ImportJob, type ImportType, type ImportTypeInfo, type Organization } from '../api'
import { useAuth } from '../auth'
import { ErrorBox, Field } from '../components/Common'
import { t } from '../i18n'

/** Нов импорт: вид, организация, файл → проверка без запис → страницата с прегледа. */
export default function ImportNew() {
  const { me } = useAuth()
  const navigate = useNavigate()
  const [params] = useSearchParams()
  const [types, setTypes] = useState<ImportTypeInfo[]>([])
  const [type, setType] = useState<ImportType>((params.get('type') as ImportType) || 'TERMINALS_STOCK')
  const [orgs, setOrgs] = useState<Organization[]>([])
  const [orgId, setOrgId] = useState<number | ''>(me?.organization.id ?? '')
  const [file, setFile] = useState<File | null>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    api<ImportTypeInfo[]>('/imports/types').then(setTypes, (e) => setError(errorText(e)))
    if (me?.role === 'ADMIN') api<Organization[]>('/organizations').then(setOrgs, () => setOrgs([]))
  }, [me?.role])

  const info = types.find((x) => x.type === type)

  const submit = async (e: React.FormEvent) => {
    e.preventDefault()
    if (!file) return
    setBusy(true)
    setError(null)
    const form = new FormData()
    form.append('type', type)
    if (orgId) form.append('organizationId', String(orgId))
    form.append('file', file)
    try {
      const job = await upload<ImportJob>('/imports', form)
      navigate(`/imports/${job.id}`)
    } catch (err) {
      setError(errorText(err))
      setBusy(false)
    }
  }

  return (
    <div className="page">
      <Link to="/imports" className="back">
        ‹ Imports
      </Link>
      <header className="page-head">
        <h1>New import</h1>
      </header>

      <form onSubmit={submit} className="stack">
        <div className="type-cards">
          {types.map((x) => (
            <label key={x.type} className={`type-card${x.type === type ? ' selected' : ''}`}>
              <input type="radio" name="type" checked={x.type === type} onChange={() => setType(x.type)} />
              <strong>{x.label}</strong>
              <span className="muted small">{x.description}</span>
            </label>
          ))}
        </div>

        {info && (
          <section className="card">
            <div className="card-head">
              <h2>Columns</h2>
              <a className="button-link" href={`/api/imports/templates/${type}`} download>
                Download template (CSV)
              </a>
            </div>
            <p className="muted small">
              The first row holds the column names; their order does not matter. Comma, semicolon (Excel with Bulgarian settings) and tab
              separators work, as do UTF-8 and Windows-1251. Up to 5,000 rows.
            </p>
            <div className="table-wrap">
              <table className="grid">
                <thead>
                  <tr>
                    <th>Column</th>
                    <th>Required</th>
                    <th>Meaning</th>
                  </tr>
                </thead>
                <tbody>
                  {info.columns.map((c) => (
                    <tr key={c.name}>
                      <td className="mono nowrap">
                        {c.name}
                        {c.aliases.length > 0 && <div className="muted small">also: {c.aliases.join(', ')}</div>}
                      </td>
                      <td>{c.required ? 'Yes' : ''}</td>
                      <td>{c.description}</td>
                    </tr>
                  ))}
                  {info.dynamicColumns && (
                    <tr>
                      <td className="mono nowrap">field:… / secret:…</td>
                      <td />
                      <td>{info.dynamicColumns}</td>
                    </tr>
                  )}
                </tbody>
              </table>
            </div>
            {type === 'TERMINALS_ASSIGN' && (
              <p className="muted small">
                Secrets in the file are stored encrypted until the import is applied, then deleted. The kept copy of the file shows *** instead.
              </p>
            )}
          </section>
        )}

        <div className="form-grid">
          {orgs.length > 1 && (
            <Field label="Organization" hint="All rows go to this organization">
              <select value={orgId} onChange={(e) => setOrgId(Number(e.target.value))}>
                {orgs.map((o) => (
                  <option key={o.id} value={o.id}>
                    {o.name}
                  </option>
                ))}
              </select>
            </Field>
          )}
          <Field label="CSV file">
            <input type="file" accept=".csv,text/csv,text/plain" onChange={(e) => setFile(e.target.files?.[0] ?? null)} required />
          </Field>
        </div>
        <ErrorBox error={error} />
        <div className="actions start">
          <button type="submit" className="primary" disabled={busy || !file}>
            {busy ? 'Checking…' : 'Check file'}
          </button>
          <span className="muted small">Nothing is saved yet – you see the result of every row first.</span>
        </div>
      </form>
      {busy && <p className="muted">{t('common.loading')}</p>}
    </div>
  )
}
