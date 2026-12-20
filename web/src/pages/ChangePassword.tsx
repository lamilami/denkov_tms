import { useState } from 'react'
import { api, errorText } from '../api'
import { useAuth } from '../auth'
import { ErrorBox, Field } from '../components/Common'
import { t } from '../i18n'

export default function ChangePassword({ forced, onDone }: { forced?: boolean; onDone?: () => void }) {
  const { refresh, signOut } = useAuth()
  const [current, setCurrent] = useState('')
  const [next, setNext] = useState('')
  const [confirm, setConfirm] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [done, setDone] = useState(false)

  const submit = async (e: React.FormEvent) => {
    e.preventDefault()
    if (next !== confirm) {
      setError(t('auth.passwordsDiffer'))
      return
    }
    setBusy(true)
    setError(null)
    try {
      await api('/auth/password', 'POST', { currentPassword: current, newPassword: next })
      setDone(true)
      await refresh()
      onDone?.()
    } catch (err) {
      setError(errorText(err))
    } finally {
      setBusy(false)
    }
  }

  if (done && !onDone) return <p>{t('auth.passwordChanged')}</p>

  return (
    <form onSubmit={submit} className="stack">
      {forced && <h1>{t('auth.changePassword')}</h1>}
      {forced && <p className="muted">{t('auth.mustChange')}</p>}
      <Field label={t('auth.currentPassword')}>
        <input type="password" value={current} onChange={(e) => setCurrent(e.target.value)} autoComplete="current-password" required autoFocus />
      </Field>
      <Field label={t('auth.newPassword')} hint={t('auth.passwordHint')}>
        <input type="password" value={next} onChange={(e) => setNext(e.target.value)} autoComplete="new-password" required minLength={10} />
      </Field>
      <Field label={t('auth.confirmPassword')}>
        <input type="password" value={confirm} onChange={(e) => setConfirm(e.target.value)} autoComplete="new-password" required />
      </Field>
      <ErrorBox error={error} />
      <div className="actions">
        {forced ? (
          <button type="button" className="link" onClick={() => void signOut()}>
            {t('auth.signOut')}
          </button>
        ) : (
          <button type="button" onClick={onDone}>
            {t('common.cancel')}
          </button>
        )}
        <button type="submit" className="primary" disabled={busy}>
          {t('common.save')}
        </button>
      </div>
    </form>
  )
}
