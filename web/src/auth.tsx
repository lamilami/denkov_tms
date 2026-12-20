import { createContext, useCallback, useContext, useEffect, useState, type ReactNode } from 'react'
import { api, ApiError, type Me, type Permission } from './api'

interface AuthState {
  me: Me | null
  loading: boolean
  refresh: () => Promise<void>
  signOut: () => Promise<void>
  can: (p: Permission) => boolean
}

const AuthContext = createContext<AuthState | null>(null)

export function AuthProvider({ children }: { children: ReactNode }) {
  const [me, setMe] = useState<Me | null>(null)
  const [loading, setLoading] = useState(true)

  // /auth/me зарежда и CSRF бисквитката, нужна за входа.
  const refresh = useCallback(async () => {
    try {
      setMe(await api<Me>('/auth/me'))
    } catch (e) {
      if (!(e instanceof ApiError && e.status === 401)) console.error(e)
      setMe(null)
    } finally {
      setLoading(false)
    }
  }, [])

  const signOut = useCallback(async () => {
    try {
      await api('/auth/logout', 'POST')
    } finally {
      setMe(null)
      await refresh()
    }
  }, [refresh])

  useEffect(() => {
    void refresh()
    // Изтекла сесия (30 мин без активност) – обратно към входа.
    const onSignedOut = () => setMe(null)
    window.addEventListener('tms:signed-out', onSignedOut)
    return () => window.removeEventListener('tms:signed-out', onSignedOut)
  }, [refresh])

  const can = useCallback((p: Permission) => !!me && !me.mustChangePassword && me.permissions.includes(p), [me])

  return <AuthContext.Provider value={{ me, loading, refresh, signOut, can }}>{children}</AuthContext.Provider>
}

export function useAuth(): AuthState {
  const ctx = useContext(AuthContext)
  if (!ctx) throw new Error('useAuth outside AuthProvider')
  return ctx
}
