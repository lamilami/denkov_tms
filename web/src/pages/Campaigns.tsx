import { useEffect, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { api, errorText, type Campaign, type CampaignCounts, type CampaignStatus } from '../api'
import { useAuth } from '../auth'
import { EnvBadge, ErrorBox } from '../components/Common'
import { fmtDate } from '../format'
import { t } from '../i18n'

export const CAMPAIGN_STATUS: Record<CampaignStatus, { label: string; cls: string }> = {
  DRAFT: { label: 'Draft', cls: 'badge-in_repair' },
  ACTIVE: { label: 'Running', cls: 'badge-active' },
  PAUSED: { label: 'Paused', cls: 'badge-pending' },
  COMPLETED: { label: 'Completed', cls: 'badge-in_stock' },
  CANCELLED: { label: 'Cancelled', cls: 'badge-retired' },
}

/** Напредък: успех / грешка / в процес / чака – отделни блокове с 2px разделител, легендата е над таблицата. */
export function Progress({ c }: { c: CampaignCounts }) {
  const inProgress = c.offered + c.downloaded
  const total = c.targeted || 1
  const parts = [
    { key: 'ok', value: c.succeeded + c.upToDate, label: 'Done' },
    { key: 'fail', value: c.failed, label: 'Failed' },
    { key: 'run', value: inProgress, label: 'In progress' },
  ]
  return (
    <div className="progress" title={`Done ${c.succeeded + c.upToDate} · failed ${c.failed} · in progress ${inProgress} · waiting ${c.waiting} of ${c.targeted}`}>
      <div className="progress-track">
        {parts.map((p) => (p.value > 0 ? <span key={p.key} className={`seg seg-${p.key}`} style={{ width: `${(p.value / total) * 100}%` }} /> : null))}
      </div>
      <span className="progress-text">
        {c.succeeded + c.upToDate} / {c.targeted} done{c.failed ? ` · ${c.failed} failed` : ''}
      </span>
    </div>
  )
}

export function ProgressLegend() {
  return (
    <div className="legend">
      <span>
        <i className="seg seg-ok" /> Done (updated or already up to date)
      </span>
      <span>
        <i className="seg seg-fail" /> Failed
      </span>
      <span>
        <i className="seg seg-run" /> In progress (offered or downloaded)
      </span>
      <span>
        <i className="seg seg-wait" /> Waiting for the terminal
      </span>
    </div>
  )
}

export default function Campaigns() {
  const { can } = useAuth()
  const navigate = useNavigate()
  const [items, setItems] = useState<Campaign[] | null>(null)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    api<Campaign[]>('/campaigns').then(setItems, (e) => setError(errorText(e)))
  }, [])

  return (
    <div className="page">
      <header className="page-head">
        <h1>{t('nav.campaigns')}</h1>
        {items && <span className="muted">{items.length} campaigns</span>}
        {can('UPDATES_MANAGE') && (
          <button className="primary" onClick={() => navigate('/campaigns/new')}>
            New campaign
          </button>
        )}
      </header>
      <p className="muted">
        A campaign offers a published file to a group of terminals at their next check. Terminals with the same or a newer version are left
        alone; a file for other models or for development never reaches them.
      </p>
      <ProgressLegend />
      <ErrorBox error={error} />
      <div className="table-wrap">
        <table className="grid clickable">
          <thead>
            <tr>
              <th>Name</th>
              <th>File</th>
              <th>Terminals</th>
              <th className="num">Order</th>
              <th>Start</th>
              <th>Status</th>
              <th>Progress</th>
            </tr>
          </thead>
          <tbody>
            {items?.map((c) => (
              <tr key={c.id} onClick={() => navigate(`/campaigns/${c.id}`)}>
                <td className="strong">{c.name}</td>
                <td className="mono nowrap">
                  {c.file.appIdentifier} {c.file.version} <EnvBadge environment={c.file.environment} />
                </td>
                <td>{c.targetSummary}</td>
                <td className="num">{c.priority}</td>
                <td className="nowrap">{fmtDate(c.startsAt)}</td>
                <td>
                  <span className={`badge ${CAMPAIGN_STATUS[c.status].cls}`}>{CAMPAIGN_STATUS[c.status].label}</span>
                </td>
                <td className="progress-cell">
                  <Progress c={c.counts} />
                </td>
              </tr>
            ))}
            {items && items.length === 0 && (
              <tr>
                <td colSpan={7} className="empty">
                  No campaigns yet.
                </td>
              </tr>
            )}
          </tbody>
        </table>
      </div>
    </div>
  )
}
