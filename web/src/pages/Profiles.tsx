import { useEffect, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { api, errorText, FISERV_PROJECTS, type Organization, type Profile } from '../api'
import { useAuth } from '../auth'
import { ErrorBox, Field } from '../components/Common'
import Modal from '../components/Modal'
import { dash, fmtDate } from '../format'
import { t } from '../i18n'

export default function Profiles() {
  const { can } = useAuth()
  const navigate = useNavigate()
  const [items, setItems] = useState<Profile[] | null>(null)
  const [processor, setProcessor] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [creating, setCreating] = useState(false)

  useEffect(() => {
    api<Profile[]>('/profiles' + (processor ? `?processor=${processor}` : '')).then(setItems, (e) => setError(errorText(e)))
  }, [processor])

  return (
    <div className="page">
      <header className="page-head">
        <h1>{t('nav.profiles')}</h1>
        {items && <span className="muted">{items.length} total</span>}
        {can('PROFILES_MANAGE') && (
          <button className="primary" onClick={() => setCreating(true)}>
            New profile
          </button>
        )}
      </header>
      <p className="muted">
        A profile holds the processor fields shared by many terminals (e.g. TSYS BIN and Agent Bank/Chain, Fiserv Group ID and Service ID).
        Each terminal inherits its profile and keeps only its own values. Processor secrets are never part of a profile.
      </p>
      <div className="filters">
        <label className="select">
          <span>Processor</span>
          <select value={processor} onChange={(e) => setProcessor(e.target.value)}>
            <option value="">{t('common.all')}</option>
            <option value="TSYS">TSYS</option>
            <option value="FISERV">Fiserv</option>
          </select>
        </label>
      </div>
      <ErrorBox error={error} />
      <div className="table-wrap">
        <table className="grid clickable">
          <thead>
            <tr>
              <th>Name</th>
              <th>Processor</th>
              <th>Fiserv project</th>
              <th>Scope</th>
              <th className="num">Fields</th>
              <th className="num">Terminals</th>
              <th>Updated</th>
            </tr>
          </thead>
          <tbody>
            {items?.map((p) => (
              <tr key={p.id} onClick={() => navigate(`/profiles/${p.id}`)}>
                <td className="strong">{p.name}</td>
                <td>{p.processor}</td>
                <td>{dash(p.fiservProject)}</td>
                <td>{p.organization ? p.organization.name : <span className="badge badge-global">Global template</span>}</td>
                <td className="num">{Object.keys(p.config).length}</td>
                <td className="num">{p.terminals}</td>
                <td>{fmtDate(p.updatedAt)}</td>
              </tr>
            ))}
            {items && items.length === 0 && (
              <tr>
                <td colSpan={7} className="empty">
                  No profiles.
                </td>
              </tr>
            )}
          </tbody>
        </table>
      </div>
      {creating && <ProfileDialog onClose={() => setCreating(false)} onSaved={(p) => navigate(`/profiles/${p.id}`)} />}
    </div>
  )
}

/** Нов профил или копие на съществуващ. */
export function ProfileDialog({ source, onClose, onSaved }: { source?: Profile; onClose: () => void; onSaved: (p: Profile) => void }) {
  const { me } = useAuth()
  const isAdmin = me?.role === 'ADMIN'
  const [orgs, setOrgs] = useState<Organization[]>([])
  const [name, setName] = useState(source ? `${source.name} (copy)` : '')
  const [processor, setProcessor] = useState<'TSYS' | 'FISERV'>(source?.processor ?? 'TSYS')
  const [project, setProject] = useState(source?.fiservProject ?? 'RDA075')
  const [scope, setScope] = useState<string>(String(me?.organization.id ?? ''))
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  useEffect(() => {
    if (isAdmin) api<Organization[]>('/organizations').then(setOrgs, () => setOrgs([]))
  }, [isAdmin])

  const submit = async (e: React.FormEvent) => {
    e.preventDefault()
    setBusy(true)
    setError(null)
    const target = scope === 'global' ? { global: true } : { organizationId: Number(scope) }
    try {
      const p = source
        ? await api<Profile>(`/profiles/${source.id}/copy`, 'POST', { name, ...target })
        : await api<Profile>('/profiles', 'POST', {
            name,
            processor,
            fiservProject: processor === 'FISERV' ? project : null,
            config: {},
            ...target,
          })
      onSaved(p)
    } catch (err) {
      setError(errorText(err))
      setBusy(false)
    }
  }

  return (
    <Modal title={source ? `Copy ${source.name}` : 'New processor profile'} onClose={onClose}>
      <form onSubmit={submit} className="stack">
        <Field label="Name">
          <input value={name} onChange={(e) => setName(e.target.value)} required autoFocus />
        </Field>
        {!source && (
          <Field label="Processor">
            <select value={processor} onChange={(e) => setProcessor(e.target.value as 'TSYS' | 'FISERV')}>
              <option value="TSYS">TSYS</option>
              <option value="FISERV">Fiserv</option>
            </select>
          </Field>
        )}
        {!source && processor === 'FISERV' && (
          <Field label="Fiserv project">
            <select value={project} onChange={(e) => setProject(e.target.value)}>
              {FISERV_PROJECTS.map((p) => (
                <option key={p}>{p}</option>
              ))}
            </select>
          </Field>
        )}
        {isAdmin && (
          <Field label="Scope" hint="A global template is visible to every organization; only administrators can change it.">
            <select value={scope} onChange={(e) => setScope(e.target.value)}>
              <option value="global">Global template</option>
              {orgs.map((o) => (
                <option key={o.id} value={o.id}>
                  {o.name}
                </option>
              ))}
            </select>
          </Field>
        )}
        {source && <p className="muted small">The copy gets all {Object.keys(source.config).length} fields and no terminals.</p>}
        <ErrorBox error={error} />
        <div className="actions">
          <button type="button" onClick={onClose}>
            {t('common.cancel')}
          </button>
          <button type="submit" className="primary" disabled={busy}>
            {source ? 'Copy' : 'Create'}
          </button>
        </div>
      </form>
    </Modal>
  )
}
