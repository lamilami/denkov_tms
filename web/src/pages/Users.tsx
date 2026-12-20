import { useCallback, useEffect, useState } from 'react'
import { api, errorText, ROLES, type Organization, type Role, type UserRow } from '../api'
import { useAuth } from '../auth'
import { ErrorBox, Field } from '../components/Common'
import Modal from '../components/Modal'
import { fmtDate } from '../format'
import { ROLE_LABELS, t } from '../i18n'
import { AdminTabs } from './Organizations'

type Dialog = null | { kind: 'create' } | { kind: 'edit'; user: UserRow } | { kind: 'password'; user: UserRow } | { kind: 'totp'; user: UserRow }

const DATECS_ONLY: Role[] = ['ADMIN', 'FILE_OPERATOR']

export default function Users() {
  const { me } = useAuth()
  const [users, setUsers] = useState<UserRow[] | null>(null)
  const [orgs, setOrgs] = useState<Organization[]>([])
  const [error, setError] = useState<string | null>(null)
  const [dialog, setDialog] = useState<Dialog>(null)

  const load = useCallback(() => {
    api<UserRow[]>('/admin/users').then(setUsers, (e) => setError(errorText(e)))
  }, [])

  useEffect(() => {
    load()
    api<Organization[]>('/organizations').then(setOrgs, () => setOrgs([]))
  }, [load])

  const done = () => {
    setDialog(null)
    load()
  }

  const unlock = async (u: UserRow) => {
    try {
      await api(`/admin/users/${u.id}/unlock`, 'POST')
      load()
    } catch (e) {
      setError(errorText(e))
    }
  }

  return (
    <div className="page">
      <header className="page-head">
        <h1>Administration</h1>
        <button className="primary" onClick={() => setDialog({ kind: 'create' })}>
          New user
        </button>
      </header>
      <AdminTabs />
      <ErrorBox error={error} />
      <div className="table-wrap">
        <table className="grid">
          <thead>
            <tr>
              <th>Username</th>
              <th>Role</th>
              <th>Organization</th>
              <th>Status</th>
              <th>2FA</th>
              <th>Last sign-in</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {users?.map((u) => (
              <tr key={u.id}>
                <td>
                  <strong>{u.username}</strong>
                  {u.email && <div className="muted small">{u.email}</div>}
                </td>
                <td>{ROLE_LABELS[u.role]}</td>
                <td>{u.organization.name}</td>
                <td>
                  {!u.enabled ? (
                    <span className="badge badge-retired">Disabled</span>
                  ) : u.lockedUntil ? (
                    <span className="badge badge-blocked">Locked until {fmtDate(u.lockedUntil)}</span>
                  ) : u.mustChangePassword ? (
                    <span className="badge badge-pending">Must change password</span>
                  ) : (
                    <span className="badge badge-active">Active</span>
                  )}
                </td>
                <td>{u.totpEnrolled ? 'Enrolled' : u.role === 'ADMIN' || u.role === 'SUPPORT' ? 'At next sign-in' : '—'}</td>
                <td>{fmtDate(u.lastLoginAt)}</td>
                <td className="row-actions">
                  <button className="link" onClick={() => setDialog({ kind: 'edit', user: u })}>
                    Edit
                  </button>
                  <button className="link" onClick={() => setDialog({ kind: 'password', user: u })}>
                    Reset password
                  </button>
                  {u.totpEnrolled && (
                    <button className="link" onClick={() => setDialog({ kind: 'totp', user: u })}>
                      Reset 2FA
                    </button>
                  )}
                  {u.lockedUntil && (
                    <button className="link" onClick={() => void unlock(u)}>
                      Unlock
                    </button>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>

      {dialog?.kind === 'create' && <UserForm orgs={orgs} onClose={() => setDialog(null)} onSaved={done} />}
      {dialog?.kind === 'edit' && (
        <UserForm orgs={orgs} user={dialog.user} self={dialog.user.id === me?.id} onClose={() => setDialog(null)} onSaved={done} />
      )}
      {dialog?.kind === 'password' && <ResetPassword user={dialog.user} onClose={() => setDialog(null)} onSaved={done} />}
      {dialog?.kind === 'totp' && <ResetTotp user={dialog.user} onClose={() => setDialog(null)} onSaved={done} />}
    </div>
  )
}

function UserForm({
  orgs,
  user,
  self,
  onClose,
  onSaved,
}: {
  orgs: Organization[]
  user?: UserRow
  self?: boolean
  onClose: () => void
  onSaved: () => void
}) {
  const [username, setUsername] = useState(user?.username ?? '')
  const [email, setEmail] = useState(user?.email ?? '')
  const [role, setRole] = useState<Role>(user?.role ?? 'VIEWER')
  const [orgId, setOrgId] = useState<number | ''>(user?.organization.id ?? orgs[0]?.id ?? '')
  const [enabled, setEnabled] = useState(user?.enabled ?? true)
  const [password, setPassword] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  const org = orgs.find((o) => o.id === orgId)
  const roleInvalid = !!org && org.type !== 'DATECS' && DATECS_ONLY.includes(role)

  const submit = async (e: React.FormEvent) => {
    e.preventDefault()
    setBusy(true)
    setError(null)
    try {
      if (user) await api(`/admin/users/${user.id}`, 'PATCH', { email, role, organizationId: orgId, enabled })
      else await api('/admin/users', 'POST', { username, email, role, organizationId: orgId, password })
      onSaved()
    } catch (err) {
      setError(errorText(err))
      setBusy(false)
    }
  }

  return (
    <Modal title={user ? `Edit ${user.username}` : 'New user'} onClose={onClose}>
      <form onSubmit={submit} className="stack">
        <Field label="Username">
          <input value={username} onChange={(e) => setUsername(e.target.value)} disabled={!!user} required autoFocus={!user} />
        </Field>
        <Field label="Email">
          <input type="email" value={email} onChange={(e) => setEmail(e.target.value)} />
        </Field>
        <Field label="Organization">
          <select value={orgId} onChange={(e) => setOrgId(Number(e.target.value))} disabled={self} required>
            {orgs.map((o) => (
              <option key={o.id} value={o.id}>
                {o.name}
              </option>
            ))}
          </select>
        </Field>
        <Field label="Role" hint={roleInvalid ? 'Administrator and File operator are for Datecs users only.' : undefined}>
          <select value={role} onChange={(e) => setRole(e.target.value as Role)} disabled={self}>
            {ROLES.map((r) => (
              <option key={r} value={r}>
                {ROLE_LABELS[r]}
              </option>
            ))}
          </select>
        </Field>
        {user ? (
          <label className="check">
            <input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} disabled={self} /> Enabled
          </label>
        ) : (
          <Field label="Initial password" hint="The user must change it at first sign-in. At least 10 characters.">
            <input type="password" value={password} onChange={(e) => setPassword(e.target.value)} autoComplete="new-password" required />
          </Field>
        )}
        {self && <p className="muted small">You cannot change your own role, organization or status.</p>}
        <ErrorBox error={error} />
        <div className="actions">
          <button type="button" onClick={onClose}>
            {t('common.cancel')}
          </button>
          <button type="submit" className="primary" disabled={busy || roleInvalid}>
            {t('common.save')}
          </button>
        </div>
      </form>
    </Modal>
  )
}

function ResetPassword({ user, onClose, onSaved }: { user: UserRow; onClose: () => void; onSaved: () => void }) {
  const [password, setPassword] = useState('')
  const [error, setError] = useState<string | null>(null)
  const submit = async (e: React.FormEvent) => {
    e.preventDefault()
    try {
      await api(`/admin/users/${user.id}/reset-password`, 'POST', { password })
      onSaved()
    } catch (err) {
      setError(errorText(err))
    }
  }
  return (
    <Modal title={`Reset password for ${user.username}`} onClose={onClose}>
      <form onSubmit={submit} className="stack">
        <p className="muted">The account is unlocked and the user must choose a new password at the next sign-in.</p>
        <Field label="New initial password" hint="At least 10 characters.">
          <input type="password" value={password} onChange={(e) => setPassword(e.target.value)} autoComplete="new-password" required autoFocus />
        </Field>
        <ErrorBox error={error} />
        <div className="actions">
          <button type="button" onClick={onClose}>
            {t('common.cancel')}
          </button>
          <button type="submit" className="primary">
            Reset password
          </button>
        </div>
      </form>
    </Modal>
  )
}

function ResetTotp({ user, onClose, onSaved }: { user: UserRow; onClose: () => void; onSaved: () => void }) {
  const [error, setError] = useState<string | null>(null)
  const submit = async () => {
    try {
      await api(`/admin/users/${user.id}/reset-totp`, 'POST')
      onSaved()
    } catch (err) {
      setError(errorText(err))
    }
  }
  return (
    <Modal title={`Reset 2FA for ${user.username}`} onClose={onClose}>
      <div className="stack">
        <p className="muted">Use this when the user has a new phone. At the next sign-in they scan a new QR code.</p>
        <ErrorBox error={error} />
        <div className="actions">
          <button type="button" onClick={onClose}>
            {t('common.cancel')}
          </button>
          <button className="danger" onClick={() => void submit()}>
            Reset 2FA
          </button>
        </div>
      </div>
    </Modal>
  )
}
