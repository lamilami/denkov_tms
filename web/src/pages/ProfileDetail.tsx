import { useCallback, useEffect, useState } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { api, errorText, FISERV_PROJECTS, type ConfigValue, type Profile } from '../api'
import { useAuth } from '../auth'
import { ErrorBox, Field, KeyValues } from '../components/Common'
import { ChangeSummary, ConfigRowsEditor, emptyRow, toConfig, toRows, type Row } from '../components/ConfigEditor'
import Modal from '../components/Modal'
import { fmtDate } from '../format'
import { t } from '../i18n'
import { ProfileDialog } from './Profiles'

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

      {copying && (
        <ProfileDialog source={p} onClose={() => setCopying(false)} onSaved={(c) => (setCopying(false), navigate(`/profiles/${c.id}`))} />
      )}
    </div>
  )
}

function ProfileEditor({ profile, onCancel, onSaved }: { profile: Profile; onCancel: () => void; onSaved: (p: Profile) => void }) {
  const [name, setName] = useState(profile.name)
  const [project, setProject] = useState(profile.fiservProject ?? '')
  const [rows, setRows] = useState<Row[]>(() => [...toRows(profile.config), emptyRow()])
  const [error, setError] = useState<string | null>(null)
  const [confirming, setConfirming] = useState<Record<string, ConfigValue> | null>(null)
  const [busy, setBusy] = useState(false)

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
      <ConfigRowsEditor rows={rows} onChange={setRows} />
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
