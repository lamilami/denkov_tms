import { useAuth } from '../auth'
import { useModels } from '../models'

/**
 * Модел от каталога. Неактивният текущ модел остава избран (терминалът си го пази), но не се предлага за смяна.
 * Празно = без модел.
 */
export function ModelSelect({ value, onChange, current }: { value: string; onChange: (v: string) => void; current?: string | null }) {
  const models = useModels()
  const options = (models ?? []).filter((m) => m.enabled || m.name === current)
  const known = !value || options.some((m) => m.name === value)
  return (
    <select value={value} onChange={(e) => onChange(e.target.value)} disabled={models === null}>
      <option value="">—</option>
      {options.map((m) => (
        <option key={m.id} value={m.name}>
          {m.name}
          {m.enabled ? '' : ' (inactive)'}
        </option>
      ))}
      {!known && <option value={value}>{value}</option>}
    </select>
  )
}

/** Отметки за модели (файл, група на кампания). Нищо отметнато = всички модели. */
export function ModelChecks({ value, onChange }: { value: string[]; onChange: (v: string[]) => void }) {
  const models = useModels()
  const { can } = useAuth()
  if (models === null) return <p className="muted small">Loading…</p>
  if (models.length === 0) {
    return <p className="muted small">No models yet.{can('MODELS_MANAGE') ? ' Add them under Administration → Models.' : ''}</p>
  }
  const toggle = (name: string) => onChange(value.includes(name) ? value.filter((x) => x !== name) : [...value, name])
  return (
    <div className="check-list">
      {models.map((m) => (
        <label key={m.id} className="check">
          <input type="checkbox" checked={value.includes(m.name)} onChange={() => toggle(m.name)} /> {m.name}
          {m.enabled ? '' : <span className="muted small"> (inactive)</span>}
        </label>
      ))}
    </div>
  )
}
