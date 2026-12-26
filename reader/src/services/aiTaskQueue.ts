/**
 * Offline AI Question Outbox Queue (R2-S3).
 * Persists pending questions in SQLite `ai_task_queue` on Android and localStorage on Web/Node,
 * draining automatically once connectivity resumes.
 */
import { isTauri } from '../storage/types.ts'

export type AiTaskStatus = 'pending' | 'done' | 'failed'

export interface OfflineAiTask {
  id: string
  bookId: string
  kind: 'question' | 'margin_q' | 'synthesis'
  payloadJson: string
  status: AiTaskStatus
  errorMsg?: string
  createdAt: number
  updatedAt: number
}

const LOCAL_KEY = 'pagewise-ai-task-queue-v1'
let memoryTasks: OfflineAiTask[] = []

function readLocal(): OfflineAiTask[] {
  try {
    if (typeof localStorage === 'undefined') return [...memoryTasks]
    const raw = localStorage.getItem(LOCAL_KEY)
    const parsed = raw ? JSON.parse(raw) : []
    return Array.isArray(parsed) ? parsed : []
  } catch {
    return [...memoryTasks]
  }
}

function writeLocal(items: OfflineAiTask[]) {
  memoryTasks = items.slice(0, 200)
  try {
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem(LOCAL_KEY, JSON.stringify(memoryTasks))
    }
  } catch {
    // Ignore quota errors
  }
}

export async function enqueueOfflineAiTask(input: {
  bookId: string
  kind?: OfflineAiTask['kind']
  payload: Record<string, unknown>
}): Promise<OfflineAiTask> {
  const now = Date.now()
  const task: OfflineAiTask = {
    id: `q-${now}-${Math.random().toString(36).slice(2, 7)}`,
    bookId: input.bookId,
    kind: input.kind ?? 'question',
    payloadJson: JSON.stringify(input.payload),
    status: 'pending',
    createdAt: now,
    updatedAt: now,
  }
  if (isTauri()) {
    try {
      const { invoke } = await import('@tauri-apps/api/core')
      await invoke('native_library_command', {
        command: 'aiQueueEnqueue',
        payload: JSON.stringify(task),
      })
      return task
    } catch {
      // Fall through to local mirror
    }
  }
  const list = readLocal().filter(t => t.id !== task.id)
  list.unshift(task)
  writeLocal(list)
  return task
}

export async function listOfflineAiTasks(status?: AiTaskStatus): Promise<OfflineAiTask[]> {
  if (isTauri()) {
    try {
      const { invoke } = await import('@tauri-apps/api/core')
      const raw = await invoke<string>('native_library_command', {
        command: 'aiQueueList',
        payload: JSON.stringify({ status: status ?? '' }),
      })
      const parsed = JSON.parse(raw)
      if (Array.isArray(parsed?.items)) {
        return parsed.items.map((it: any) => ({
          id: String(it.id ?? ''),
          bookId: String(it.bookId ?? ''),
          kind: (it.kind === 'margin_q' || it.kind === 'synthesis' ? it.kind : 'question'),
          payloadJson: String(it.payloadJson ?? '{}'),
          status: (it.status === 'done' || it.status === 'failed' ? it.status : 'pending'),
          errorMsg: it.errorMsg ? String(it.errorMsg) : undefined,
          createdAt: Number(it.createdAt ?? 0),
          updatedAt: Number(it.updatedAt ?? 0),
        }))
      }
    } catch {
      // Fallback to local cache
    }
  }
  const items = readLocal()
  return status ? items.filter(t => t.status === status) : items
}

export async function updateOfflineAiTask(id: string, status: AiTaskStatus, errorMsg = ''): Promise<void> {
  const now = Date.now()
  if (isTauri()) {
    try {
      const { invoke } = await import('@tauri-apps/api/core')
      await invoke('native_library_command', {
        command: 'aiQueueUpdate',
        payload: JSON.stringify({ id, status, errorMsg }),
      })
      return
    } catch {
      // Fallback to local mirror
    }
  }
  writeLocal(readLocal().map(t => (t.id === id ? { ...t, status, errorMsg, updatedAt: now } : t)))
}

export async function deleteOfflineAiTask(id: string): Promise<void> {
  if (isTauri()) {
    try {
      const { invoke } = await import('@tauri-apps/api/core')
      await invoke('native_library_command', {
        command: 'aiQueueDelete',
        payload: JSON.stringify({ id }),
      })
      return
    } catch {
      // Fallback to local mirror
    }
  }
  writeLocal(readLocal().filter(t => t.id !== id))
}

export async function drainOfflineAiQueue(
  handler: (task: OfflineAiTask) => Promise<void>,
): Promise<{ processed: number; failed: number }> {
  const pending = await listOfflineAiTasks('pending')
  let processed = 0
  let failed = 0
  for (const task of pending) {
    try {
      await handler(task)
      await updateOfflineAiTask(task.id, 'done', '')
      processed++
    } catch (err) {
      await updateOfflineAiTask(task.id, 'failed', err instanceof Error ? err.message.slice(0, 200) : 'failed')
      failed++
    }
  }
  return { processed, failed }
}
