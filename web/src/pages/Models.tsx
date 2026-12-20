import { useCallback, useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import { api, errorText, query, type DeviceType, type TerminalModel } from '../api'
import { ErrorBox, Field } from '../components/Common'
import Modal from '../components/Modal'
import { t } from '../i18n'
import { invalidateModels } from '../models'
import { AdminTabs } from './Organizations'

const DEVICE_TYPES: { value: DeviceType; label: string }[] = [
  { value: 'ANDROID', label: 'Android' },
  { value: 'NON_ANDROID', label: 'Non-Android' },
]

/** Каталог с модели терминали: терминалите, файловете и кампаниите избират модел оттук. */
export default function Models() {
  const [items, setItems] = useState<TerminalModel[] | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [editing, setEditing] = useState<TerminalModel | 'new' | null>(null)

  const load = useCallback(() => {
    invalidateModels()
    api<TerminalModel[]>('/models').then(setItems, (e) => setError(errorText(e)))
  }, [])
  useEffect(load, [load])

  const remove = async (m: TerminalModel) => {
    if (!window.confirm(`Delete model ${m.name}?`)) return
    setError(null)
    try {
      await api(`/admin/models/${m.id}`, 'DELETE')
      load()
    } catch (e) {
      setError(errorText(e))
    }
  }

  return (
    <div className="page">
      <header className="page-head">
        <h1>Administration</h1>
        <button className="primary" onClick={() => setEditing('new')}>
          New model
        </button>
      </header>
      <AdminTabs />
      <p className="muted">
        Terminals, files and campaigns choose a model from this list, so firmware for a model always reaches it. Renaming a model renames it
        everywhere. A model that is no longer sold is deactivated: its terminals keep it, but it cannot be chosen for new ones.
      </p>
      <ErrorBox error={error} />
      <div className="table-wrap">
        <table className="grid">
          <thead>
            <tr>
              <th>Model</th>
              <th>Manufacturer</th>
              <th>Device type</th>
              <th className="num">Terminals</th>
              <th className="num">Files</th>
              <th>Status</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {items?.map((m) => (
              <tr key={m.id}>
                <td>
                  <strong>{m.name}</strong>
                  {m.description && <div className="muted small">{m.description}</div>}
                </td>
                <td>{m.manufacturer ?? '—'}</td>
                <td>{DEVICE_TYPES.find((d) => d.value === m.deviceType)?.label}</td>
                <td className="num">{m.terminals > 0 ? <Link to={`/terminals${query({ model: m.name })}`}>{m.terminals}</Link> : 0}</td>
                <td className="num">{m.files}</td>
                <td>{m.enabled ? <span className="badge badge-active">Active</span> : <span className="badge badge-retired">Inactive</span>}</td>
                <td className="row-actions">
                  <button className="link" onClick={() => setEditing(m)}>
                    Edit
                  </button>
                  {m.terminals === 0 && m.files === 0 && (
                    <button className="link danger-text" onClick={() => void remove(m)}>
                      Delete
                    </button>
                  )}
                </td>
              </tr>
            ))}
            {items?.length === 0 && (
              <tr>
                <td colSpan={7} className="muted">
                  No models yet – add the first one.
                </td>
              </tr>
            )}
          </tbody>
        </table>
      </div>
      {editing && (
        <ModelDialog
          model={editing === 'new' ? undefined : editing}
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

function ModelDialog({ model, onClose, onSaved }: { model?: TerminalModel; onClose: () => void; onSaved: () => void }) {
  const [name, setName] = useState(model?.name ?? '')
  const [manufacturer, setManufacturer] = useState(model?.manufacturer ?? 'Datecs')
  const [deviceType, setDeviceType] = useState<DeviceType>(model?.deviceType ?? 'ANDROID')
  const [description, setDescription] = useState(model?.description ?? '')
  const [enabled, setEnabled] = useState(model?.enabled ?? true)
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const renamed = model && name.trim() !== model.name
  const used = model ? model.terminals + model.files : 0

  const submit = async (e: React.FormEvent) => {
    e.preventDefault()
    setBusy(true)
    setError(null)
    const body = { name, manufacturer, deviceType, description, enabled }
    try {
      if (model) await api(`/admin/models/${model.id}`, 'PATCH', body)
      else await api('/admin/models', 'POST', body)
      onSaved()
    } catch (err) {
      setError(errorText(err))
      setBusy(false)
    }
  }

  return (
    <Modal title={model ? `Edit ${model.name}` : 'New model'} onClose={onClose}>
      <form onSubmit={submit} className="stack">
        <div className="form-grid">
          <Field label="Name" hint="As printed on the device, e.g. DX8000">
            <input value={name} onChange={(e) => setName(e.target.value)} required maxLength={32} autoFocus />
          </Field>
          <Field label="Manufacturer">
            <input value={manufacturer} onChange={(e) => setManufacturer(e.target.value)} maxLength={60} />
          </Field>
          <Field label="Device type">
            <select value={deviceType} onChange={(e) => setDeviceType(e.target.value as DeviceType)}>
              {DEVICE_TYPES.map((d) => (
                <option key={d.value} value={d.value}>
                  {d.label}
                </option>
              ))}
            </select>
          </Field>
        </div>
        <Field label="Description">
          <textarea value={description} onChange={(e) => setDescription(e.target.value)} rows={2} maxLength={500} />
        </Field>
        {model && (
          <label className="check">
            <input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} /> Active – can be chosen for new terminals
          </label>
        )}
        {renamed && used > 0 && (
          <div className="warning-box">
            {model.terminals} terminal(s), {model.files} file(s) and the campaigns for {model.name} will show the new name.
          </div>
        )}
        {model && !enabled && model.enabled && model.terminals > 0 && (
          <div className="warning-box">{model.terminals} terminal(s) keep this model; it can no longer be chosen for new ones.</div>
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
