import { Navigate, Route, Routes } from 'react-router-dom'
import { useAuth } from './auth'
import Layout from './components/Layout'
import Login from './pages/Login'
import ChangePassword from './pages/ChangePassword'
import Terminals from './pages/Terminals'
import TerminalDetailPage from './pages/TerminalDetail'
import Users from './pages/Users'
import Audit from './pages/Audit'
import Merchants from './pages/Merchants'
import MerchantDetailPage from './pages/MerchantDetail'
import Profiles from './pages/Profiles'
import ProfileDetailPage from './pages/ProfileDetail'
import Imports from './pages/Imports'
import ImportNew from './pages/ImportNew'
import ImportDetail from './pages/ImportDetail'
import Organizations from './pages/Organizations'
import Models from './pages/Models'
import Dashboard from './pages/Dashboard'
import Heartbeat from './pages/Heartbeat'
import Files from './pages/Files'
import Campaigns from './pages/Campaigns'
import CampaignNew from './pages/CampaignNew'
import CampaignDetail from './pages/CampaignDetail'
import { t } from './i18n'

export default function App() {
  const { me, loading, can } = useAuth()

  if (loading) return <div className="splash">{t('common.loading')}</div>
  if (!me) return <Login />
  if (me.mustChangePassword) {
    return (
      <div className="auth-page">
        <div className="auth-card">
          <Brand />
          <ChangePassword forced />
        </div>
      </div>
    )
  }

  const home = can('MONITORING_VIEW') ? '/dashboard' : can('TERMINALS_VIEW') ? '/terminals' : can('AUDIT_VIEW') ? '/audit' : '/users'
  return (
    <Layout>
      <Routes>
        {can('MONITORING_VIEW') && <Route path="/dashboard" element={<Dashboard />} />}
        {can('MONITORING_VIEW') && <Route path="/heartbeat" element={<Heartbeat />} />}
        {can('UPDATES_VIEW') && <Route path="/files" element={<Files />} />}
        {can('UPDATES_VIEW') && <Route path="/campaigns" element={<Campaigns />} />}
        {can('UPDATES_MANAGE') && <Route path="/campaigns/new" element={<CampaignNew />} />}
        {can('UPDATES_VIEW') && <Route path="/campaigns/:id" element={<CampaignDetail />} />}
        {can('TERMINALS_VIEW') && <Route path="/terminals" element={<Terminals />} />}
        {can('TERMINALS_VIEW') && <Route path="/terminals/:id" element={<TerminalDetailPage />} />}
        {can('MERCHANTS_VIEW') && <Route path="/merchants" element={<Merchants />} />}
        {can('MERCHANTS_VIEW') && <Route path="/merchants/:id" element={<MerchantDetailPage />} />}
        {can('PROFILES_VIEW') && <Route path="/profiles" element={<Profiles />} />}
        {can('PROFILES_VIEW') && <Route path="/profiles/:id" element={<ProfileDetailPage />} />}
        {can('IMPORTS') && <Route path="/imports" element={<Imports />} />}
        {can('IMPORTS') && <Route path="/imports/new" element={<ImportNew />} />}
        {can('IMPORTS') && <Route path="/imports/:id" element={<ImportDetail />} />}
        {can('USERS_MANAGE') && <Route path="/users" element={<Users />} />}
        {can('ORGANIZATIONS_MANAGE') && <Route path="/organizations" element={<Organizations />} />}
        {can('MODELS_MANAGE') && <Route path="/models" element={<Models />} />}
        {can('AUDIT_VIEW') && <Route path="/audit" element={<Audit />} />}
        <Route path="*" element={<Navigate to={home} replace />} />
      </Routes>
    </Layout>
  )
}

export function Brand() {
  return (
    <div className="brand">
      <span className="brand-mark" aria-hidden>
        <svg viewBox="0 0 32 32" width="28" height="28">
          <rect width="32" height="32" rx="7" fill="currentColor" />
          <rect x="9" y="6" width="14" height="20" rx="2.5" fill="white" />
          <rect x="12" y="9" width="8" height="5" rx="1" fill="currentColor" />
        </svg>
      </span>
      <span className="brand-name">{t('appName')}</span>
    </div>
  )
}
