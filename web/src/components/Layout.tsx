import { useState, type ReactNode } from 'react'
import { NavLink, useLocation } from 'react-router-dom'
import { useAuth } from '../auth'
import { Brand } from '../App'
import { ROLE_LABELS, t } from '../i18n'
import Modal from './Modal'
import ChangePassword from '../pages/ChangePassword'

export default function Layout({ children }: { children: ReactNode }) {
  const { me, can, signOut } = useAuth()
  const { pathname } = useLocation()
  const [changing, setChanging] = useState(false)
  if (!me) return null

  return (
    <div className="shell">
      <aside className="sidebar">
        <Brand />
        <nav>
          {can('MONITORING_VIEW') && <NavLink to="/dashboard">{t('nav.dashboard')}</NavLink>}
          {can('TERMINALS_VIEW') && <NavLink to="/terminals">{t('nav.terminals')}</NavLink>}
          {can('MONITORING_VIEW') && <NavLink to="/heartbeat">{t('nav.heartbeat')}</NavLink>}
          {can('MERCHANTS_VIEW') && <NavLink to="/merchants">{t('nav.merchants')}</NavLink>}
          {can('PROFILES_VIEW') && <NavLink to="/profiles">{t('nav.profiles')}</NavLink>}
          {can('UPDATES_VIEW') && <NavLink to="/files">{t('nav.files')}</NavLink>}
          {can('UPDATES_VIEW') && <NavLink to="/campaigns">{t('nav.campaigns')}</NavLink>}
          {can('IMPORTS') && <NavLink to="/imports">{t('nav.imports')}</NavLink>}
          {can('AUDIT_VIEW') && <NavLink to="/audit">{t('nav.audit')}</NavLink>}
          {can('USERS_MANAGE') && (
            <NavLink to="/users" className={({ isActive }) => (isActive || pathname.startsWith('/organizations') ? 'active' : '')}>
              {t('nav.users')}
            </NavLink>
          )}
        </nav>
        <div className="sidebar-foot">
          <div className="who">
            <strong>{me.username}</strong>
            <span>
              {ROLE_LABELS[me.role]} · {me.organization.name}
            </span>
          </div>
          <button className="link" onClick={() => setChanging(true)}>
            {t('auth.changePassword')}
          </button>
          <button className="link" onClick={() => void signOut()}>
            {t('auth.signOut')}
          </button>
        </div>
      </aside>
      <main className="content">{children}</main>
      {changing && (
        <Modal title={t('auth.changePassword')} onClose={() => setChanging(false)}>
          <ChangePassword onDone={() => setChanging(false)} />
        </Modal>
      )}
    </div>
  )
}
