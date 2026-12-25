/**
 * Persistent grounded AI artifacts service (D6).
 * Uses native SQLite `ai_artifacts` table via `library.aiArtifactList/Save/Delete`
 * when running inside Android native shell, falling back to localStorage on web.
 */
import { isTauri } from '../storage/types'

export interface AiArtifactRecord {
  id: string
  bookId: string
  kind: 'summary' | 'qa' | 'synthesis' | 'card'
  title: string
  bodyMarkdown: string
  citationsJson: string
  model?: string
  updatedAt: number
}

const LOCAL_KEY = 'pagewise-ai-artifacts-v1'

function readLocal(): AiArtifactRecord[] {
  try {
    const raw = localStorage.getItem(LOCAL_KEY)
    const parsed = raw ? JSON.parse(raw) : []
    return Array.isArray(parsed) ? parsed : []
  } catch {
    return []
  }
}

function writeLocal(items: AiArtifactRecord[]) {
  try {
    localStorage.setItem(LOCAL_KEY, JSON.stringify(items.slice(0, 500)))
  } catch {
    // Ignore storage quota errors
  }
}

export async function listAiArtifacts(bookId: string): Promise<AiArtifactRecord[]> {
  if (isTauri()) {
    try {
      const { invoke } = await import('@tauri-apps/api/core')
      const res = await invoke<string>('native_library_command', {
        command: 'aiArtifactList',
        payload: JSON.stringify({ bookId }),
      })
      const parsed = JSON.parse(res)
      if (Array.isArray(parsed?.items)) {
        return parsed.items.map((it: any) => ({
          id: String(it.id ?? ''),
          bookId: String(it.bookId ?? ''),
          kind: (it.kind === 'summary' || it.kind === 'qa' || it.kind === 'synthesis' || it.kind === 'card' ? it.kind : 'summary'),
          title: String(it.title ?? ''),
          bodyMarkdown: String(it.bodyMarkdown ?? it.content ?? ''),
          citationsJson: String(it.citationsJson ?? '[]'),
          model: it.model ? String(it.model) : undefined,
          updatedAt: Number(it.updatedAt ?? 0),
        }))
      }
    } catch {
      // Fall back to local cache
    }
  }
  return readLocal()
    .filter(a => !bookId || a.bookId === bookId)
    .sort((a, b) => b.updatedAt - a.updatedAt)
}

export async function saveAiArtifact(record: AiArtifactRecord): Promise<void> {
  if (isTauri()) {
    try {
      const { invoke } = await import('@tauri-apps/api/core')
      await invoke('native_library_command', {
        command: 'aiArtifactSave',
        payload: JSON.stringify({ ...record, content: record.bodyMarkdown }),
      })
    } catch {
      // Fall through to local mirror
    }
  }
  const list = readLocal().filter(item => item.id !== record.id)
  list.unshift({ ...record, updatedAt: record.updatedAt || Date.now() })
  writeLocal(list)
}

export async function deleteAiArtifact(id: string): Promise<void> {
  if (isTauri()) {
    try {
      const { invoke } = await import('@tauri-apps/api/core')
      await invoke('native_library_command', {
        command: 'aiArtifactDelete',
        payload: JSON.stringify({ id }),
      })
    } catch {
      // Fall through to local mirror
    }
  }
  writeLocal(readLocal().filter(item => item.id !== id))
}
