import { useCallback, useEffect, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { api, APP_TYPES, errorText, fmtBytes, uploadWithProgress, type AppType, type Environment, type FileItem } from '../api'
import { useAuth } from '../auth'
import { EnvBadge, ErrorBox, Field } from '../components/Common'
import Modal from '../components/Modal'
import { ModelChecks } from '../components/ModelPicker'
import { fmtDate } from '../format'
import { t } from '../i18n'

export const APP_LABELS: Record<AppType, string> = {
  APK: 'BlueServ app (APK)',
  FR: 'Firmware',
  PINPAD: 'PIN pad',
  CEMV: 'Contact EMV config',
  CLEMV: 'Contactless EMV config',
  CPAKEY: 'CA keys (contact)',
  CLAKEY: 'CA keys (contactless)',
}

const STATUS: Record<FileItem['status'], { label: string; cls: string }> = {
  DRAFT: { label: 'Draft', cls: 'badge-in_repair' },
  PUBLISHED: { label: 'Published', cls: 'badge-active' },
  ARCHIVED: { label: 'Archived', cls: 'badge-retired' },
}

/** Файлове за обновяване: качване (неизменяемо), публикуване, архив; от публикуван файл – кампания. */
export default function Files() {
  const { can } = useAuth()
  const navigate = useNavigate()
  const manage = can('UPDATES_MANAGE')
  const [items, setItems] = useState<FileItem[] | null>(null)
  const [app, setApp] = useState('')
  const [status, setStatus] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [uploading, setUploading] = useState(false)

  const load = useCallback(() => {
    const q = new URLSearchParams()
    if (app) q.set('app', app)
    if (status) q.set('status', status)
    api<FileItem[]>('/files' + (q.toString() ? `?${q}` : '')).then(setItems, (e) => setError(errorText(e)))
  }, [app, status])
  useEffect(load, [load])

  const act = async (f: FileItem, action: 'publish' | 'archive') => {
    setError(null)
    try {
      await api(`/files/${f.id}/${action}`, 'POST')
      load()
    } catch (e) {
      setError(errorText(e))
    }
  }

  return (
    <div className="page">
      <header className="page-head">
        <h1>{t('nav.files')}</h1>
        {items && <span className="muted">{items.length} files</span>}
        {manage && (
          <button className="primary" onClick={() => setUploading(true)}>
            Upload file
          </button>
        )}
      </header>
      <p className="muted">
        A file cannot be changed after upload – a new build is a new version. Draft → Published (can be used in a campaign) → Archived.
      </p>
      <div className="filters">
        <label className="select">
          <span>Type</span>
          <select value={app} onChange={(e) => setApp(e.target.value)}>
            <option value="">{t('common.all')}</option>
            {APP_TYPES.map((a) => (
              <option key={a} value={a}>
                {APP_LABELS[a]}
              </option>
            ))}
          </select>
        </label>
        <label className="select">
          <span>Status</span>
          <select value={status} onChange={(e) => setStatus(e.target.value)}>
            <option value="">{t('common.all')}</option>
            <option value="DRAFT">Draft</option>
            <option value="PUBLISHED">Published</option>
            <option value="ARCHIVED">Archived</option>
          </select>
        </label>
      </div>
      <ErrorBox error={error} />
      <div className="table-wrap">
        <table className="grid">
          <thead>
            <tr>
              <th>Type</th>
              <th>Version</th>
              <th>Models</th>
              <th className="num">Size</th>
              <th>SHA-256</th>
              <th>Uploaded</th>
              <th>Status</th>
              <th className="num">Campaigns</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {items?.map((f) => (
              <tr key={f.id}>
                <td>
                  <strong>{f.appIdentifier}</strong>
                  <div className="muted small">{APP_LABELS[f.appIdentifier]}</div>
                </td>
                <td className="mono nowrap">
                  {f.version} <EnvBadge environment={f.environment} />
                  {f.notes && <div className="muted small notes-inline">{f.notes}</div>}
                </td>
                <td>{f.models.length ? f.models.join(', ') : <span className="muted">All models</span>}</td>
                <td className="num nowrap">{fmtBytes(f.size)}</td>
                <td className="mono small" title={`SHA-256 ${f.sha256}\nMD5 ${f.md5}`}>
                  {f.sha256.slice(0, 12)}…
                </td>
                <td className="nowrap">
                  {fmtDate(f.createdAt)}
                  <div className="muted small">{f.createdBy ?? 'script'}</div>
                </td>
                <td>
                  <span className={`badge ${STATUS[f.status].cls}`}>{STATUS[f.status].label}</span>
                </td>
                <td className="num">
                  {f.campaigns}
                  {f.activeCampaigns ? <div className="muted small">{f.activeCampaigns} running</div> : null}
                </td>
                <td className="row-actions">
                  {manage && f.status === 'DRAFT' && (
                    <button className="link" onClick={() => void act(f, 'publish')}>
                      Publish
                    </button>
                  )}
                  {manage && f.status === 'PUBLISHED' && (
                    <button className="link" onClick={() => navigate(`/campaigns/new?fileId=${f.id}`)}>
                      New campaign
                    </button>
                  )}
                  {manage && f.status !== 'ARCHIVED' && (
                    <button className="link" onClick={() => void act(f, 'archive')}>
                      Archive
                    </button>
                  )}
                  {manage && (
                    <a className="link-a" href={`/api/files/${f.id}/content`} download>
                      Download
                    </a>
                  )}
                </td>
              </tr>
            ))}
            {items && items.length === 0 && (
              <tr>
                <td colSpan={9} className="empty">
                  No files.
                </td>
              </tr>
            )}
          </tbody>
        </table>
      </div>
      {uploading && (
        <UploadDialog
          onClose={() => setUploading(false)}
          onDone={() => {
            setUploading(false)
            load()
          }}
        />
      )}
    </div>
  )
}

function UploadDialog({ onClose, onDone }: { onClose: () => void; onDone: () => void }) {
  const [app, setApp] = useState<AppType>('APK')
  const [version, setVersion] = useState('')
  const [environment, setEnvironment] = useState<Environment>('PRODUCTION')
  const [models, setModels] = useState<string[]>([])
  const [notes, setNotes] = useState('')
  const [file, setFile] = useState<File | null>(null)
  const [progress, setProgress] = useState<number | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [done, setDone] = useState<FileItem | null>(null)

  const submit = async (e: React.FormEvent) => {
    e.preventDefault()
    if (!file) return
    setError(null)
    setProgress(0)
    const form = new FormData()
    form.append('appIdentifier', app)
    form.append('version', version)
    form.append('environment', environment)
    form.append('models', models.join(','))
    form.append('notes', notes)
    form.append('file', file)
    try {
      setDone(await uploadWithProgress<FileItem>('/files', form, setProgress))
    } catch (err) {
      setError(errorText(err))
      setProgress(null)
    }
  }

  if (done) {
    return (
      <Modal title="File uploaded" onClose={onDone}>
        <div className="stack">
          <p>
            <strong>
              {done.appIdentifier} {done.version}
            </strong>{' '}
            is saved as a <strong>draft</strong>. Check the checksum against the build, then publish it to use it in a campaign.
          </p>
          <div className="kv">
            <div>
              <dt>Size</dt>
              <dd>{fmtBytes(done.size)}</dd>
            </div>
            <div>
              <dt>SHA-256</dt>
              <dd className="mono small break">{done.sha256}</dd>
            </div>
            <div>
              <dt>MD5</dt>
              <dd className="mono small">{done.md5}</dd>
            </div>
          </div>
          <div className="actions">
            <button className="primary" onClick={onDone}>
              {t('common.close')}
            </button>
          </div>
        </div>
      </Modal>
    )
  }

  return (
    <Modal title="Upload file" onClose={progress === null ? onClose : () => undefined} wide>
      <form onSubmit={submit} className="stack">
        <div className="form-grid">
          <Field label="Type">
            <select value={app} onChange={(e) => setApp(e.target.value as AppType)}>
              {APP_TYPES.map((a) => (
                <option key={a} value={a}>
                  {APP_LABELS[a]}
                </option>
              ))}
            </select>
          </Field>
          <Field label="Version" hint="Must be new for this type, e.g. 17.2.0">
            <input value={version} onChange={(e) => setVersion(e.target.value)} required className="mono" />
          </Field>
          <Field label="Environment" hint="Development files only reach development terminals">
            <select value={environment} onChange={(e) => setEnvironment(e.target.value as Environment)}>
              <option value="PRODUCTION">Production</option>
              <option value="DEVELOPMENT">Development</option>
            </select>
          </Field>
          <Field label="Models" hint="None ticked = all models. Tick them for firmware!">
            <ModelChecks value={models} onChange={setModels} />
          </Field>
        </div>
        <Field label="Notes">
          <textarea value={notes} onChange={(e) => setNotes(e.target.value)} rows={2} />
        </Field>
        <Field label="File" hint="Up to 512 MB">
          <input type="file" onChange={(e) => setFile(e.target.files?.[0] ?? null)} required />
        </Field>
        {progress !== null && (
          <div className="upload-progress" aria-label="Upload progress">
            <span style={{ width: `${Math.round(progress * 100)}%` }} />
            <em>{progress < 1 ? `${Math.round(progress * 100)} %` : 'Checking and saving…'}</em>
          </div>
        )}
        <ErrorBox error={error} />
        <div className="actions">
          <button type="button" onClick={onClose} disabled={progress !== null}>
            {t('common.cancel')}
          </button>
          <button type="submit" className="primary" disabled={progress !== null || !file || !version.trim()}>
            Upload
          </button>
        </div>
      </form>
    </Modal>
  )
}
