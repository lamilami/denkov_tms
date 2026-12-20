import type { ConfigValue } from '../api'

/** Редактор на плоски процесорни полета (processorConfig): име → текст, число или true/false. */
export type Kind = 'text' | 'number' | 'boolean'
export interface Row {
  key: string
  kind: Kind
  value: string
}

const SECRET_KEYS = ['authenticationcode', 'factor1', 'factor2', 'did', 'genkey']

export function toRows(config: Record<string, unknown>): Row[] {
  return Object.entries(config).map(([key, v]) => ({
    key,
    kind: typeof v === 'number' ? 'number' : typeof v === 'boolean' ? 'boolean' : 'text',
    value: String(v),
  }))
}

export const emptyRow = (): Row => ({ key: '', kind: 'text', value: '' })

export function toConfig(rows: Row[]): { config: Record<string, ConfigValue>; error: string | null } {
  const config: Record<string, ConfigValue> = {}
  for (const r of rows) {
    const key = r.key.trim()
    if (!key && !r.value.trim()) continue
    if (!/^[A-Za-z][A-Za-z0-9_]{0,63}$/.test(key)) return { config, error: `Invalid field name "${key}"` }
    if (SECRET_KEYS.includes(key.toLowerCase())) return { config, error: `"${key}" is a processor secret – set it under Secrets` }
    if (key in config) return { config, error: `Duplicate field "${key}"` }
    if (r.kind === 'number') {
      const n = Number(r.value)
      if (r.value.trim() === '' || Number.isNaN(n)) return { config, error: `"${key}" must be a number` }
      config[key] = n
    } else if (r.kind === 'boolean') config[key] = r.value === 'true'
    else config[key] = r.value
  }
  return { config, error: null }
}

export function ConfigRowsEditor({ rows, onChange }: { rows: Row[]; onChange: (rows: Row[]) => void }) {
  const update = (i: number, change: Partial<Row>) => onChange(rows.map((r, j) => (j === i ? { ...r, ...change } : r)))
  return (
    <div className="config-editor">
      <div className="config-row config-head">
        <span>Field</span>
        <span>Type</span>
        <span>Value</span>
        <span />
      </div>
      {rows.map((r, i) => (
        <div className="config-row" key={i}>
          <input className="mono" value={r.key} placeholder="fieldName" onChange={(e) => update(i, { key: e.target.value })} />
          <select
            value={r.kind}
            onChange={(e) => update(i, { kind: e.target.value as Kind, value: e.target.value === 'boolean' ? 'true' : r.value })}
          >
            <option value="text">Text</option>
            <option value="number">Number</option>
            <option value="boolean">true / false</option>
          </select>
          {r.kind === 'boolean' ? (
            <select value={r.value} onChange={(e) => update(i, { value: e.target.value })}>
              <option value="true">true</option>
              <option value="false">false</option>
            </select>
          ) : (
            <input
              className="mono"
              value={r.value}
              onChange={(e) => update(i, { value: e.target.value })}
              inputMode={r.kind === 'number' ? 'decimal' : undefined}
            />
          )}
          <button type="button" className="icon" aria-label="Remove field" onClick={() => onChange(rows.filter((_, j) => j !== i))}>
            ×
          </button>
        </div>
      ))}
      <div>
        <button type="button" className="link" onClick={() => onChange([...rows, emptyRow()])}>
          + Add field
        </button>
      </div>
    </div>
  )
}

export function ChangeSummary({ before, after }: { before: Record<string, unknown>; after: Record<string, unknown> }) {
  const keys = [...new Set([...Object.keys(before), ...Object.keys(after)])]
  const changes = keys.filter((k) => before[k] !== after[k])
  if (changes.length === 0) return <p className="muted">No field changes.</p>
  return (
    <table className="grid">
      <thead>
        <tr>
          <th>Field</th>
          <th>Before</th>
          <th>After</th>
        </tr>
      </thead>
      <tbody>
        {changes.map((k) => (
          <tr key={k}>
            <td className="mono">{k}</td>
            <td className="mono">{k in before ? String(before[k]) : <span className="muted">—</span>}</td>
            <td className="mono">{k in after ? String(after[k]) : <span className="muted">removed</span>}</td>
          </tr>
        ))}
      </tbody>
    </table>
  )
}
