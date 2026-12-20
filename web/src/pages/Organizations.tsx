import { useCallback, useEffect, useState } from 'react'
import { NavLink } from 'react-router-dom'
import { api, errorText, type OrganizationAdmin } from '../api'
import { useAuth } from '../auth'
import { ErrorBox, Field } from '../components/Common'
import Modal from '../components/Modal'
import { t } from '../i18n'

/** Раздели на Администрацията. */
export function AdminTabs() {
  const { can } = useAuth()
  return (
    <nav className="tabs">
      {can('USERS_MANAGE') && <NavLink to="/users">Users</NavLink>}
      {can('ORGANIZATIONS_MANAGE') && <NavLink to="/organizations">Organizations</NavLink>}
      {can('MODELS_MANAGE') && <NavLink to="/models">Models</NavLink>}
    </nav>
  )
}

export default function Organizations() {
  const { me } = useAuth()
  const [items, setItems] = useState<OrganizationAdmin[] | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [editing, setEditing] = useState<OrganizationAdmin | 'new' | null>(null)

  const load = useCallback(() => {
    api<OrganizationAdmin[]>('/admin/organizations').then(setItems, (e) => setError(errorText(e)))
  }, [])
  useEffect(load, [load])

  return (
    <div className="page">
      <header className="page-head">
        <h1>Administration</h1>
        <button className="primary" onClick={() => setEditing('new')}>
          New organization
        </button>
      </header>
      <AdminTabs />
      <p className="muted">
        An organization is Datecs or a distributor. Its users see only its merchants and terminals. A disabled organization cannot sign in;
        its terminals keep working.
      </p>
      <ErrorBox error={error} />
      <div className="table-wrap">
        <table className="grid">
          <thead>
            <tr>
              <th>Name</th>
              <th>Type</th>
              <th>Contact</th>
              <th className="num">Users</th>
              <th className="num">Merchants</th>
              <th className="num">Terminals</th>
              <th>Status</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {items?.map((o) => (
              <tr key={o.id}>
                <td>
                  <strong>{o.name}</strong>
                  {o.address && <div className="muted small">{o.address}</div>}
                </td>
                <td>{o.type === 'DATECS' ? 'Datecs' : 'Distributor'}</td>
                <td>
                  {o.contactName ?? '—'}
                  {(o.contactPhone || o.contactEmail) && (
                    <div className="muted small">{[o.contactPhone, o.contactEmail].filter(Boolean).join(' · ')}</div>
                  )}
                </td>
                <td className="num">{o.users}</td>
                <td className="num">{o.merchants}</td>
                <td className="num">{o.terminals}</td>
                <td>{o.enabled ? <span className="badge badge-active">Active</span> : <span className="badge badge-retired">Disabled</span>}</td>
                <td className="row-actions">
                  <button className="link" onClick={() => setEditing(o)}>
                    Edit
                  </button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {editing && (
        <OrganizationDialog
          org={editing === 'new' ? undefined : editing}
          own={editing !== 'new' && editing.id === me?.organization.id}
          onClose={() => setEditing(null)}
          onSaved={() => {
            setEditing(null)
            load()
          }}
        />
      )}
    </div>
  )
}

function OrganizationDialog({
  org,
  own,
  onClose,
  onSaved,
}: {
  org?: OrganizationAdmin
  own: boolean
  onClose: () => void
  onSaved: () => void
}) {
  const [name, setName] = useState(org?.name ?? '')
  const [contactName, setContactName] = useState(org?.contactName ?? '')
  const [contactPhone, setContactPhone] = useState(org?.contactPhone ?? '')
  const [contactEmail, setContactEmail] = useState(org?.contactEmail ?? '')
  const [address, setAddress] = useState(org?.address ?? '')
  const [notes, setNotes] = useState(org?.notes ?? '')
  const [enabled, setEnabled] = useState(org?.enabled ?? true)
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const canDisable = org && org.type !== 'DATECS' && !own

  const submit = async (e: React.FormEvent) => {
    e.preventDefault()
    setBusy(true)
    setError(null)
    const body = { name, contactName, contactPhone, contactEmail, address, notes, enabled: org ? enabled : undefined }
    try {
      if (org) await api(`/admin/organizations/${org.id}`, 'PATCH', body)
      else await api('/admin/organizations', 'POST', body)
      onSaved()
    } catch (err) {
      setError(errorText(err))
      setBusy(false)
    }
  }

  return (
    <Modal title={org ? `Edit ${org.name}` : 'New organization'} onClose={onClose} wide>
      <form onSubmit={submit} className="stack">
        {!org && <p className="muted">A new organization is a distributor. Add its users under Users, choosing this organization.</p>}
        <div className="form-grid">
          <Field label="Name">
            <input value={name} onChange={(e) => setName(e.target.value)} required autoFocus />
          </Field>
          <Field label="Contact person">
            <input value={contactName} onChange={(e) => setContactName(e.target.value)} />
          </Field>
          <Field label="Phone">
            <input value={contactPhone} onChange={(e) => setContactPhone(e.target.value)} />
          </Field>
          <Field label="E-mail">
            <input type="email" value={contactEmail} onChange={(e) => setContactEmail(e.target.value)} />
          </Field>
        </div>
        <Field label="Address">
          <input value={address} onChange={(e) => setAddress(e.target.value)} />
        </Field>
        <Field label="Notes">
          <textarea value={notes} onChange={(e) => setNotes(e.target.value)} rows={2} />
        </Field>
        {org && (
          <label className="check">
            <input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} disabled={!canDisable} /> Active – its
            users can sign in
          </label>
        )}
        {org && !canDisable && <p className="muted small">The Datecs organization and your own organization cannot be disabled.</p>}
        {org && canDisable && !enabled && org.enabled && (
          <div className="warning-box">{org.users} user(s) of {org.name} will be signed out and cannot sign in. Terminals keep working.</div>
        )}
        <ErrorBox error={error} />
        <div className="actions">
          <button type="button" onClick={onClose}>
            {t('common.cancel')}
          </button>
          <button type="submit" className="primary" disabled={busy}>
            {t('common.save')}
          </button>
        </div>
      </form>
    </Modal>
  )
}
