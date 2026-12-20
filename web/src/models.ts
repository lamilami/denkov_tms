import { useEffect, useState } from 'react'
import { api, type TerminalModel } from './api'

// Каталогът с модели се чете веднъж и се пази, докато администратор не го промени (Администрация → Models).
let cache: Promise<TerminalModel[]> | null = null

function load(): Promise<TerminalModel[]> {
  if (!cache) {
    cache = api<TerminalModel[]>('/models').catch((e) => {
      cache = null
      throw e
    })
  }
  return cache
}

/** null докато се зарежда; при грешка – празен списък. */
export function useModels(): TerminalModel[] | null {
  const [models, setModels] = useState<TerminalModel[] | null>(null)
  useEffect(() => {
    let alive = true
    load().then(
      (m) => alive && setModels(m),
      () => alive && setModels([]),
    )
    return () => {
      alive = false
    }
  }, [])
  return models
}

export function invalidateModels() {
  cache = null
}
