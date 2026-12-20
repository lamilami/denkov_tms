import { useCallback, useEffect, useState } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { api, errorText, FISERV_PROJECTS, type ConfigValue, type Profile } from '../api'
import { useAuth } from '../auth'
import { ErrorBox, Field, KeyValues } from '../components/Common'
import Modal from '../components/Modal'
import { fmtDate } from '../format'
import { t } from '../i18n'
import { ProfileDialog } from './Profiles'

type Kind = 'text' | 'number' | 'boolean'
interface Row {
  key: string
  kind: Kind
  value: string
}

const SECRET_KEYS = ['authenticationcode', 'factor1', 'factor2', 'did', 'genkey']

function toRows(config: Record<string, ConfigValue>): Row[] {
  return Object.entries(config).map(([key, v]) => ({
    key,
    kind: typeof v === 'number' ? 'number' : typeof v === 'boolean' ? 'boolean' : 'text',
    value: String(v),
  }))
}

function toConfig(rows: Row[]): { config: Record<string, ConfigValue>; error: string | null } {
  const config: Record<string, ConfigValue> = {}
  for (const r of rows) {
    const key = r.key.trim()
    if (!key && !r.value.trim()) continue
    if (!/^[A-Za-z][A-Za-z0-9_]{0,63}$/.test(key)) return { config, error: `Invalid field name "${key}"` }
    if (SECRET_KEYS.includes(key.toLowerCase())) return { config, error: `"${key}" is a processor secret – it is set per terminal` }
    if (key in config) return { config, error: `Duplicate field "${key}"` }
    if (r.kind === 'number') {
      const n = Number(r.value)
      if (r.value.trim() === '' || Number.isNaN(n)) return { config, error: `"${key}" must be a number` }
      config[key] = n
    } else if (r.kind === 'boolean') config[key] = r.value === 'true'
    else config[key] = r.value
  }
  return { config, error: null }
}

export default function ProfileDetailPage() {
  const { id } = useParams()
  const { can } = useAuth()
  const navigate = useNavigate()
  const [p, setP] = useState<Profile | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [editing, setEditing] = useState(false)
  const [copying, setCopying] = useState(false)

  const load = useCallback(() => {
    api<Profile>(`/profiles/${id}`).then(setP, (e) => setError(errorText(e)))
  }, [id])
  useEffect(load, [load])

  if (error && !p) {
    return (
      <div className="page">
        <Link to="/profiles" className="back">
          ‹ {t('nav.profiles')}
        </Link>
        <ErrorBox error={error} />
      </div>
    )
  }
  if (!p) return <div className="page muted">{t('common.loading')}</div>

  return (
    <div className="page">
      <Link to="/profiles" className="back">
        ‹ {t('nav.profiles')}
      </Link>
      <header className="page-head">
        <div>
          <h1>{p.name}</h1>
          <div className="subtitle">
            <span>
              {p.processor}
              {p.fiservProject ? ` · ${p.fiservProject}` : ''}
            </span>
            {p.organization ? <span>{p.organization.name}</span> : <span className="badge badge-global">Global template</span>}
            <span>
              Used by {p.terminals} terminal{p.terminals === 1 ? '' : 's'}
            </span>
          </div>
        </div>
        <div className="actions">
          {can('PROFILES_MANAGE') && <button onClick={() => setCopying(true)}>Copy</button>}
          {p.editable && !editing && (
            <button className="primary" onClick={() => setEditing(true)}>
              Edit
            </button>
          )}
        </div>
      </header>

      {!p.editable && can('PROFILES_MANAGE') && !p.organization && (
        <p className="muted small">Global templates are changed by administrators. Copy it to make a profile for your organization.</p>
      )}

      {editing ? (
        <ProfileEditor profile={p} onCancel={() => setEditing(false)} onSaved={(next) => (setP(next), setEditing(false))} />
      ) : (
        <>
          <section className="card">
            <h2>Fields</h2>
            {Object.keys(p.config).length === 0 ? (
              <p className="muted">No fields yet.</p>
            ) : (
              <KeyValues rows={Object.entries(p.config).map(([k, v]) => [k, <span className="mono">{String(v)}</span>])} />
            )}
          </section>
          <section className="card">
            <h2>Details</h2>
            <KeyValues
              rows={[
                ['Processor', p.processor],
                ['Fiserv project', p.fiservProject],
                ['Scope', p.organization ? p.organization.name : 'Global template'],
                ['Terminals', String(p.terminals)],
                ['Created', fmtDate(p.createdAt)],
                ['Updated', fmtDate(p.updatedAt)],
              ]}
            />
          </section>
        </>
      )}

      {copying && <ProfileDialog source={p} onClose={() => setCopying(false)} onSaved={(c) => (setCopying(false), navigate(`/profiles/${c.id}`))} />}
    </div>
  )
}

function ProfileEditor({ profile, onCancel, onSaved }: { profile: Profile; onCancel: () => void; onSaved: (p: Profile) => void }) {
  const [name, setName] = useState(profile.name)
  const [project, setProject] = useState(profile.fiservProject ?? '')
  const [rows, setRows] = useState<Row[]>(() => [...toRows(profile.config), { key: '', kind: 'text', value: '' }])
  const [error, setError] = useState<string | null>(null)
  const [confirming, setConfirming] = useState<Record<string, ConfigValue> | null>(null)
  const [busy, setBusy] = useState(false)

  const update = (i: number, change: Partial<Row>) => setRows(rows.map((r, j) => (j === i ? { ...r, ...change } : r)))

  const review = (e: React.FormEvent) => {
    e.preventDefault()
    const { config, error } = toConfig(rows)
    setError(error)
    if (!error) setConfirming(config)
  }

  const save = async (config: Record<string, ConfigValue>) => {
    setBusy(true)
    try {
      onSaved(
        await api<Profile>(`/profiles/${profile.id}`, 'PATCH', {
          name,
          fiservProject: profile.processor === 'FISERV' ? project : undefined,
          config,
        }),
      )
    } catch (err) {
      setError(errorText(err))
      setConfirming(null)
      setBusy(false)
    }
  }

  return (
    <form className="card stack" onSubmit={review}>
      <div className="form-grid">
        <Field label="Name">
          <input value={name} onChange={(e) => setName(e.target.value)} required />
        </Field>
        {profile.processor === 'FISERV' && (
          <Field label="Fiserv project">
            <select value={project} onChange={(e) => setProject(e.target.value)}>
              {FISERV_PROJECTS.map((p) => (
                <option key={p}>{p}</option>
              ))}
            </select>
          </Field>
        )}
      </div>
      <div>
        <h2>Fields</h2>
        <p className="muted small">Field names are sent to the terminal exactly as written (processorConfig). Secrets are set per terminal.</p>
      </div>
      <div className="config-editor">
        <div className="config-row config-head">
          <span>Field</span>
          <span>Type</span>
          <span>Value</span>
          <span />
        </div>
        {rows.map((r, i) => (
          <div className="config-row" key={i}>
            <input className="mono" value={r.key} placeholder="fieldName" onChange={(e) => update(i, { key: e.target.value })} />
            <select value={r.kind} onChange={(e) => update(i, { kind: e.target.value as Kind, value: e.target.value === 'boolean' ? 'true' : r.value })}>
              <option value="text">Text</option>
              <option value="number">Number</option>
              <option value="boolean">true / false</option>
            </select>
            {r.kind === 'boolean' ? (
              <select value={r.value} onChange={(e) => update(i, { value: e.target.value })}>
                <option value="true">true</option>
                <option value="false">false</option>
              </select>
            ) : (
              <input className="mono" value={r.value} onChange={(e) => update(i, { value: e.target.value })} inputMode={r.kind === 'number' ? 'decimal' : undefined} />
            )}
            <button type="button" className="icon" aria-label="Remove field" onClick={() => setRows(rows.filter((_, j) => j !== i))}>
              ×
            </button>
          </div>
        ))}
        <div>
          <button type="button" className="link" onClick={() => setRows([...rows, { key: '', kind: 'text', value: '' }])}>
            + Add field
          </button>
        </div>
      </div>
      <ErrorBox error={error} />
      <div className="actions">
        <button type="button" onClick={onCancel}>
          {t('common.cancel')}
        </button>
        <button type="submit" className="primary">
          Review and save
        </button>
      </div>

      {confirming && (
        <Modal title="Save profile" onClose={() => setConfirming(null)}>
          <div className="stack">
            <ChangeSummary before={profile.config} after={confirming} />
            {profile.terminals > 0 && (
              <div className="warning-box">
                {profile.terminals} terminal{profile.terminals === 1 ? '' : 's'} use this profile and get the new values at their next
                check.
              </div>
            )}
            <div className="actions">
              <button onClick={() => setConfirming(null)}>{t('common.cancel')}</button>
              <button className="primary" disabled={busy} onClick={() => void save(confirming)}>
                {t('common.save')}
              </button>
            </div>
          </div>
        </Modal>
      )}
    </form>
  )
}

function ChangeSummary({ before, after }: { before: Record<string, ConfigValue>; after: Record<string, ConfigValue> }) {
  const keys = [...new Set([...Object.keys(before), ...Object.keys(after)])]
  const changes = keys.filter((k) => before[k] !== after[k])
  if (changes.length === 0) return <p className="muted">No field changes.</p>
  return (
    <table className="grid">
      <thead>
        <tr>
          <th>Field</th>
          <th>Before</th>
          <th>After</th>
        </tr>
      </thead>
      <tbody>
        {changes.map((k) => (
          <tr key={k}>
            <td className="mono">{k}</td>
            <td className="mono">{k in before ? String(before[k]) : <span className="muted">—</span>}</td>
            <td className="mono">{k in after ? String(after[k]) : <span className="muted">removed</span>}</td>
          </tr>
        ))}
      </tbody>
    </table>
  )
}
