import { useEffect, useState } from 'react'
import QRCode from 'qrcode'
import { api, errorText, type LoginResponse } from '../api'
import { useAuth } from '../auth'
import { Brand } from '../App'
import { ErrorBox, Field } from '../components/Common'
import { t } from '../i18n'

type Step = { kind: 'password' } | { kind: 'totp' } | { kind: 'setup'; uri: string; secret: string }

export default function Login() {
  const { refresh } = useAuth()
  const [step, setStep] = useState<Step>({ kind: 'password' })
  const [username, setUsername] = useState('')
  const [password, setPassword] = useState('')
  const [code, setCode] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  const submitPassword = async (e: React.FormEvent) => {
    e.preventDefault()
    setBusy(true)
    setError(null)
    try {
      const r = await api<LoginResponse>('/auth/login', 'POST', { username, password })
      setPassword('')
      if (r.status === 'OK') await refresh()
      else if (r.status === 'TOTP_REQUIRED') setStep({ kind: 'totp' })
      else setStep({ kind: 'setup', uri: r.otpauthUri!, secret: r.secret! })
    } catch (err) {
      setError(errorText(err))
    } finally {
      setBusy(false)
    }
  }

  const submitCode = async (e: React.FormEvent) => {
    e.preventDefault()
    setBusy(true)
    setError(null)
    try {
      await api<LoginResponse>('/auth/totp', 'POST', { code })
      await refresh()
    } catch (err) {
      setError(errorText(err))
      setCode('')
      if (err instanceof Error && err.message === 'Sign in again') setStep({ kind: 'password' })
    } finally {
      setBusy(false)
    }
  }

  const back = () => {
    setStep({ kind: 'password' })
    setCode('')
    setError(null)
  }

  return (
    <div className="auth-page">
      <div className="auth-card">
        <Brand />
        {step.kind === 'password' && (
          <form onSubmit={submitPassword} className="stack">
            <h1>{t('auth.signIn')}</h1>
            <Field label={t('auth.username')}>
              <input value={username} onChange={(e) => setUsername(e.target.value)} autoComplete="username" autoFocus required />
            </Field>
            <Field label={t('auth.password')}>
              <input
                type="password"
                value={password}
                onChange={(e) => setPassword(e.target.value)}
                autoComplete="current-password"
                required
              />
            </Field>
            <ErrorBox error={error} />
            <button type="submit" className="primary block" disabled={busy}>
              {t('auth.signIn')}
            </button>
          </form>
        )}

        {step.kind !== 'password' && (
          <form onSubmit={submitCode} className="stack">
            <h1>{step.kind === 'setup' ? t('auth.totpSetupTitle') : t('auth.totpTitle')}</h1>
            {step.kind === 'setup' ? (
              <>
                <p className="muted">{t('auth.totpSetupPrompt')}</p>
                <QrImage uri={step.uri} />
                <p className="muted small">
                  {t('auth.totpManual')} <code className="secret">{step.secret.replace(/(.{4})/g, '$1 ').trim()}</code>
                </p>
              </>
            ) : (
              <p className="muted">{t('auth.totpPrompt')}</p>
            )}
            <Field label={t('auth.code')}>
              <input
                className="code-input"
                value={code}
                onChange={(e) => setCode(e.target.value.replace(/\D/g, '').slice(0, 6))}
                inputMode="numeric"
                autoComplete="one-time-code"
                autoFocus
                required
                pattern="\d{6}"
              />
            </Field>
            <ErrorBox error={error} />
            <button type="submit" className="primary block" disabled={busy || code.length !== 6}>
              {t('auth.verify')}
            </button>
            <button type="button" className="link" onClick={back}>
              {t('auth.back')}
            </button>
          </form>
        )}
      </div>
    </div>
  )
}

function QrImage({ uri }: { uri: string }) {
  const [src, setSrc] = useState<string | null>(null)
  useEffect(() => {
    QRCode.toDataURL(uri, { margin: 1, width: 200 }).then(setSrc, () => setSrc(null))
  }, [uri])
  return <div className="qr">{src ? <img src={src} alt="TOTP QR code" width={200} height={200} /> : null}</div>
}
