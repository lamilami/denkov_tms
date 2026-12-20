import { useEffect, useMemo, useState } from 'react'
import { Link, useNavigate, useSearchParams } from 'react-router-dom'
import { api, errorText, type Campaign, type CampaignTarget, type FileItem, type Organization, type TargetPreview } from '../api'
import { ErrorBox, Field } from '../components/Common'
import { ModelChecks } from '../components/ModelPicker'
import { t } from '../i18n'
import { APP_LABELS } from './Files'

/** Нова кампания: файл, група терминали (с преглед колко ще го получат), ред на инсталиране, старт. */
export default function CampaignNew() {
  const navigate = useNavigate()
  const [params] = useSearchParams()
  const [files, setFiles] = useState<FileItem[]>([])
  const [orgs, setOrgs] = useState<Organization[]>([])
  const [fileId, setFileId] = useState<number | ''>(params.get('fileId') ? Number(params.get('fileId')) : '')
  const [name, setName] = useState('')
  const [nameTouched, setNameTouched] = useState(false)
  const [all, setAll] = useState(true)
  const [orgIds, setOrgIds] = useState<number[]>([])
  const [models, setModels] = useState<string[]>([])
  const [processors, setProcessors] = useState<string[]>([])
  const [sns, setSns] = useState('')
  const [priority, setPriority] = useState('1')
  const [when, setWhen] = useState<'now' | 'later'>('now')
  const [startsAt, setStartsAt] = useState('')
  const [notes, setNotes] = useState('')
  const [preview, setPreview] = useState<TargetPreview | null>(null)
  const [previewError, setPreviewError] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  useEffect(() => {
    api<FileItem[]>('/files?status=PUBLISHED').then(setFiles, (e) => setError(errorText(e)))
    api<Organization[]>('/organizations?forCampaign=true').then(setOrgs, () => setOrgs([]))
  }, [])

  const file = files.find((f) => f.id === fileId)
  useEffect(() => {
    if (file && !nameTouched) setName(`${file.appIdentifier} ${file.version}`)
  }, [file, nameTouched])

  const target: CampaignTarget = useMemo(
    () => ({
      all,
      organizationIds: all ? [] : orgIds,
      models: all ? [] : models,
      processors: all ? [] : processors,
      sns: all ? [] : split(sns),
    }),
    [all, orgIds, models, processors, sns],
  )

  // Преглед: колко терминала ще получат файла – при всяка промяна (с малко забавяне).
  useEffect(() => {
    if (!fileId) return
    const h = setTimeout(() => {
      api<TargetPreview>('/campaigns/preview', 'POST', { fileId, target }).then(
        (p) => (setPreview(p), setPreviewError(null)),
        (e) => (setPreview(null), setPreviewError(errorText(e))),
      )
    }, 300)
    return () => clearTimeout(h)
  }, [fileId, target])

  const submit = async (start: boolean) => {
    setBusy(true)
    setError(null)
    try {
      const c = await api<Campaign>('/campaigns', 'POST', {
        name,
        fileId,
        target,
        priority: Number(priority),
        startsAt: when === 'later' && startsAt ? new Date(startsAt).toISOString() : null,
        notes,
        start,
      })
      navigate(`/campaigns/${c.id}`)
    } catch (err) {
      setError(errorText(err))
      setBusy(false)
    }
  }

  const toggle = <T,>(list: T[], v: T) => (list.includes(v) ? list.filter((x) => x !== v) : [...list, v])

  return (
    <div className="page">
      <Link to="/campaigns" className="back">
        ‹ {t('nav.campaigns')}
      </Link>
      <header className="page-head">
        <h1>New campaign</h1>
      </header>

      <section className="card stack">
        <h2>File</h2>
        <div className="form-grid">
          <Field label="Published file">
            <select value={fileId} onChange={(e) => setFileId(e.target.value ? Number(e.target.value) : '')}>
              <option value="">Choose…</option>
              {files.map((f) => (
                <option key={f.id} value={f.id}>
                  {f.appIdentifier} {f.version}
                  {f.environment === 'DEVELOPMENT' ? ' (DEV)' : ''} – {APP_LABELS[f.appIdentifier]}
                </option>
              ))}
            </select>
          </Field>
          <Field label="Campaign name">
            <input value={name} onChange={(e) => (setName(e.target.value), setNameTouched(true))} required />
          </Field>
          <Field label="Install order" hint="1 is installed first, e.g. firmware 1, app 2">
            <input value={priority} onChange={(e) => setPriority(e.target.value.replace(/\D/g, '').slice(0, 2))} inputMode="numeric" />
          </Field>
        </div>
        {file && (
          <p className="muted small">
            {file.models.length ? `Only for ${file.models.join(', ')}.` : 'For all models.'}{' '}
            {file.environment === 'DEVELOPMENT' ? 'Development build – only development terminals get it.' : ''}
          </p>
        )}
      </section>

      <section className="card stack">
        <h2>Terminals</h2>
        <label className="check">
          <input type="radio" checked={all} onChange={() => setAll(true)} /> All active terminals
        </label>
        <label className="check">
          <input type="radio" checked={!all} onChange={() => setAll(false)} /> Only terminals that match all of these:
        </label>
        {!all && (
          <div className="target-grid">
            <Field label="Organizations" hint="None ticked = any">
              <div className="check-list">
                {orgs.map((o) => (
                  <label key={o.id} className="check">
                    <input type="checkbox" checked={orgIds.includes(o.id)} onChange={() => setOrgIds(toggle(orgIds, o.id))} /> {o.name}
                  </label>
                ))}
              </div>
            </Field>
            <Field label="Processors" hint="None ticked = any">
              <div className="check-list">
                {['TSYS', 'FISERV'].map((p) => (
                  <label key={p} className="check">
                    <input type="checkbox" checked={processors.includes(p)} onChange={() => setProcessors(toggle(processors, p))} /> {p}
                  </label>
                ))}
              </div>
            </Field>
            <Field label="Models" hint="None ticked = any">
              <ModelChecks value={models} onChange={setModels} />
            </Field>
            <Field label="Serial numbers" hint="One per line or comma-separated – e.g. a pilot group">
              <textarea value={sns} onChange={(e) => setSns(e.target.value)} rows={4} className="mono" />
            </Field>
          </div>
        )}
        {fileId === '' ? (
          <p className="muted">Choose a file to see how many terminals get it.</p>
        ) : previewError ? (
          <ErrorBox error={previewError} />
        ) : preview ? (
          <div className="info-box">
            <strong>{preview.targeted.toLocaleString()}</strong> active terminal(s) will get this file at their next check
            {preview.incompatible ? `; ${preview.incompatible} more match but are another model or a production terminal for a development file` : ''}.
            Terminals that already have this or a newer version are skipped.
            {preview.sample.length > 0 && (
              <div className="muted small mono">
                {preview.sample.join(', ')}
                {preview.targeted > preview.sample.length ? ' …' : ''}
              </div>
            )}
          </div>
        ) : null}
      </section>

      <section className="card stack">
        <h2>Start</h2>
        <label className="check">
          <input type="radio" checked={when === 'now'} onChange={() => setWhen('now')} /> Now
        </label>
        <label className="check">
          <input type="radio" checked={when === 'later'} onChange={() => setWhen('later')} /> At{' '}
          <input type="datetime-local" value={startsAt} onChange={(e) => (setStartsAt(e.target.value), setWhen('later'))} />
        </label>
        <Field label="Notes">
          <textarea value={notes} onChange={(e) => setNotes(e.target.value)} rows={2} />
        </Field>
        <ErrorBox error={error} />
        <div className="actions start">
          <button className="primary" disabled={busy || !fileId || !name.trim()} onClick={() => void submit(true)}>
            Create and start
          </button>
          <button disabled={busy || !fileId || !name.trim()} onClick={() => void submit(false)}>
            Save as draft
          </button>
        </div>
      </section>
    </div>
  )
}

function split(v: string): string[] {
  return v
    .split(/[\s,;]+/)
    .map((x) => x.trim())
    .filter(Boolean)
}
