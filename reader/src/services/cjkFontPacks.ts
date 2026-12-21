/**
 * Optional offline CJK font pack manager (D2).
 *
 * The 3 large CJK WOFF2 fonts (~45 MB total) live in `reader/font-packs/cjk/`
 * instead of the base APK bundle. Users may import them offline with strict
 * SHA-256 verification into:
 *   - Tauri: $APPDATA/font-packs/<file>
 *   - Web:   IndexedDB database `pagewise-cjk-font-packs`
 *
 * Installed packs are registered as FontFace instances inside the app document
 * and every EPUB iframe via `injectInstalledCjkPacksIntoDoc(doc)`.
 */
import { isTauri } from '../storage/types.ts'

export type CjkFontPackId = 'source-han-serif' | 'source-han-sans' | 'wenkai-screen'

export interface CjkFontPackSpec {
  id: CjkFontPackId
  file: string
  family: string
  weightRange: string
  bytes: number
  sha256: string
  label: string
  labelEn: string
}

export const CJK_FONT_PACKS: readonly CjkFontPackSpec[] = [
  {
    id: 'source-han-serif',
    file: 'SourceHanSerifSC-VF.woff2',
    family: 'PW Source Han Serif',
    weightRange: '250 900',
    bytes: 19747252,
    sha256: '3b9451444b4a3554ab061a43cb79dc11c72c0dbc381f148c56c542dca9c0a7e3',
    label: '思源宋体（可选离线包）',
    labelEn: 'Source Han Serif SC (optional pack)',
  },
  {
    id: 'source-han-sans',
    file: 'SourceHanSansSC-VF.woff2',
    family: 'PW Source Han Sans',
    weightRange: '250 900',
    bytes: 14270432,
    sha256: '085cc88c530b9c434165ab926f81608a55b24e60e05719f3d41340ac45d9c62f',
    label: '思源黑体（可选离线包）',
    labelEn: 'Source Han Sans SC (optional pack)',
  },
  {
    id: 'wenkai-screen',
    file: 'LXGWWenKaiScreen.woff2',
    family: 'PW WenKai Screen',
    weightRange: '400',
    bytes: 11346884,
    sha256: '0df865c564cfad8f2117c216fe5b96f37aa1290f269f21721e215321fb29f6c3',
    label: '霞鹜文楷（可选离线包）',
    labelEn: 'LXGW WenKai Screen (optional pack)',
  },
] as const

const IDB_NAME = 'pagewise-cjk-font-packs'
const IDB_STORE = 'packs'
const MAX_PACK_BYTES = 48 * 1024 * 1024

export function getCjkFontPackSpec(packId: CjkFontPackId): CjkFontPackSpec {
  const spec = CJK_FONT_PACKS.find(p => p.id === packId)
  if (!spec) throw new Error(`Unknown CJK font pack: ${packId}`)
  return spec
}

function toHex(buffer: ArrayBuffer): string {
  const view = new Uint8Array(buffer)
  let out = ''
  for (let i = 0; i < view.length; i++) out += view[i].toString(16).padStart(2, '0')
  return out
}

function toExactUint8(bytes: Uint8Array | ArrayBuffer): Uint8Array<ArrayBuffer> {
  if (bytes instanceof ArrayBuffer) return new Uint8Array(bytes.slice(0))
  const copy = new ArrayBuffer(bytes.byteLength)
  const view = new Uint8Array(copy)
  view.set(bytes)
  return view
}

export async function verifyCjkFontPackBytes(
  packId: CjkFontPackId,
  bytes: Uint8Array | ArrayBuffer,
): Promise<{ ok: true; sha256: string; bytes: number } | { ok: false; error: string }> {
  let spec: CjkFontPackSpec
  try {
    spec = getCjkFontPackSpec(packId)
  } catch (error) {
    return { ok: false, error: error instanceof Error ? error.message : 'unknown_pack' }
  }
  const byteLength = bytes.byteLength
  if (byteLength <= 0 || byteLength > MAX_PACK_BYTES) {
    return { ok: false, error: 'size_out_of_bounds' }
  }
  if (byteLength !== spec.bytes) {
    return { ok: false, error: 'size_mismatch' }
  }
  const view = toExactUint8(bytes)
  if (
    view.byteLength < 4 ||
    view[0] !== 0x77 || view[1] !== 0x4f || view[2] !== 0x46 || view[3] !== 0x32
  ) {
    return { ok: false, error: 'invalid_woff2_signature' }
  }
  const digest = await crypto.subtle.digest('SHA-256', view.buffer)
  const actual = toHex(digest)
  if (actual !== spec.sha256) {
    return { ok: false, error: 'sha256_mismatch' }
  }
  return { ok: true, sha256: actual, bytes: view.byteLength }
}

function openPackDb(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    if (typeof indexedDB === 'undefined') {
      reject(new Error('indexeddb_unavailable'))
      return
    }
    const req = indexedDB.open(IDB_NAME, 1)
    req.onupgradeneeded = () => {
      const db = req.result
      if (!db.objectStoreNames.contains(IDB_STORE)) db.createObjectStore(IDB_STORE)
    }
    req.onsuccess = () => resolve(req.result)
    req.onerror = () => reject(req.error ?? new Error('indexeddb_open_failed'))
  })
}

async function idbGet(key: string): Promise<ArrayBuffer | null> {
  const db = await openPackDb()
  try {
    return await new Promise<ArrayBuffer | null>((resolve, reject) => {
      const tx = db.transaction(IDB_STORE, 'readonly')
      const req = tx.objectStore(IDB_STORE).get(key)
      req.onsuccess = () => resolve((req.result as ArrayBuffer | undefined) ?? null)
      req.onerror = () => reject(req.error ?? new Error('indexeddb_read_failed'))
    })
  } finally {
    db.close()
  }
}

async function idbPut(key: string, value: ArrayBuffer): Promise<void> {
  const db = await openPackDb()
  try {
    await new Promise<void>((resolve, reject) => {
      const tx = db.transaction(IDB_STORE, 'readwrite')
      tx.objectStore(IDB_STORE).put(value, key)
      tx.oncomplete = () => resolve()
      tx.onerror = () => reject(tx.error ?? new Error('indexeddb_write_failed'))
      tx.onabort = () => reject(tx.error ?? new Error('indexeddb_write_aborted'))
    })
  } finally {
    db.close()
  }
}

async function idbDelete(key: string): Promise<void> {
  const db = await openPackDb()
  try {
    await new Promise<void>((resolve, reject) => {
      const tx = db.transaction(IDB_STORE, 'readwrite')
      tx.objectStore(IDB_STORE).delete(key)
      tx.oncomplete = () => resolve()
      tx.onerror = () => reject(tx.error ?? new Error('indexeddb_delete_failed'))
    })
  } finally {
    db.close()
  }
}

async function idbKeys(): Promise<Set<string>> {
  const db = await openPackDb()
  try {
    return await new Promise<Set<string>>((resolve, reject) => {
      const tx = db.transaction(IDB_STORE, 'readonly')
      const req = tx.objectStore(IDB_STORE).getAllKeys()
      req.onsuccess = () => resolve(new Set((req.result as IDBValidKey[]).map(String)))
      req.onerror = () => reject(req.error ?? new Error('indexeddb_keys_failed'))
    })
  } finally {
    db.close()
  }
}

async function tauriPackPath(file: string): Promise<{ dir: string; path: string }> {
  const { appDataDir, join } = await import('@tauri-apps/api/path')
  const dir = await join(await appDataDir(), 'font-packs')
  return { dir, path: await join(dir, file) }
}

const packBytesMemory = new Map<CjkFontPackId, ArrayBuffer>()
const injectedPackFaces = new WeakMap<Document, Map<CjkFontPackId, FontFace>>()

export async function listInstalledCjkPacks(): Promise<CjkFontPackId[]> {
  const installed: CjkFontPackId[] = []
  if (isTauri()) {
    try {
      const { exists } = await import('@tauri-apps/plugin-fs')
      for (const spec of CJK_FONT_PACKS) {
        const { path } = await tauriPackPath(spec.file)
        if (await exists(path)) installed.push(spec.id)
      }
      return installed
    } catch {
      return []
    }
  }
  try {
    const keys = await idbKeys()
    for (const spec of CJK_FONT_PACKS) {
      if (keys.has(spec.id)) installed.push(spec.id)
    }
  } catch {
    return []
  }
  return installed
}

async function readInstalledPackBytes(packId: CjkFontPackId): Promise<ArrayBuffer | null> {
  const cached = packBytesMemory.get(packId)
  if (cached) return cached
  const spec = getCjkFontPackSpec(packId)
  let raw: ArrayBuffer | null = null
  if (isTauri()) {
    try {
      const { exists, readFile } = await import('@tauri-apps/plugin-fs')
      const { path } = await tauriPackPath(spec.file)
      if (!(await exists(path))) return null
      const data = await readFile(path)
      raw = data.buffer.slice(data.byteOffset, data.byteOffset + data.byteLength) as ArrayBuffer
    } catch {
      return null
    }
  } else {
    try {
      raw = await idbGet(spec.id)
    } catch {
      return null
    }
  }
  if (!raw) return null
  const check = await verifyCjkFontPackBytes(packId, raw)
  if (!check.ok) return null
  packBytesMemory.set(packId, raw)
  return raw
}

export async function installCjkFontPackFromBytes(
  packId: CjkFontPackId,
  bytes: Uint8Array | ArrayBuffer,
): Promise<CjkFontPackSpec> {
  const spec = getCjkFontPackSpec(packId)
  if (bytes.byteLength <= 0 || bytes.byteLength > MAX_PACK_BYTES) {
    throw new Error('CJK font pack verification failed (size_out_of_bounds)')
  }
  if (bytes.byteLength !== spec.bytes) {
    throw new Error('CJK font pack verification failed (size_mismatch)')
  }
  // Single defensive copy: verify and persist the exact same isolated bytes (prevents TOCTOU).
  const normalized = toExactUint8(bytes)
  const check = await verifyCjkFontPackBytes(packId, normalized)
  if (!check.ok) throw new Error(`CJK font pack verification failed (${check.error})`)
  const buffer = normalized.buffer
  if (isTauri()) {
    const { exists, mkdir, writeFile } = await import('@tauri-apps/plugin-fs')
    const { dir, path } = await tauriPackPath(spec.file)
    if (!(await exists(dir))) await mkdir(dir, { recursive: true })
    await writeFile(path, normalized)
  } else {
    await idbPut(spec.id, buffer)
  }
  packBytesMemory.set(spec.id, buffer)
  if (typeof document !== 'undefined') {
    await injectInstalledCjkPacksIntoDoc(document).catch(() => {})
  }
  return spec
}

export async function installCjkFontPackFromFile(
  packId: CjkFontPackId,
  file?: File,
): Promise<CjkFontPackSpec | null> {
  if (file) {
    const spec = getCjkFontPackSpec(packId)
    if (file.size !== spec.bytes) {
      throw new Error('CJK font pack verification failed (size_mismatch)')
    }
    return installCjkFontPackFromBytes(packId, await file.arrayBuffer())
  }
  if (isTauri()) {
    const { open } = await import('@tauri-apps/plugin-dialog')
    const spec = getCjkFontPackSpec(packId)
    const picked = await open({
      title: `导入 ${spec.label}`,
      filters: [{ name: 'WOFF2 Font Pack', extensions: ['woff2'] }],
    })
    if (typeof picked !== 'string') return null
    const { readFile } = await import('@tauri-apps/plugin-fs')
    const data = await readFile(picked)
    return installCjkFontPackFromBytes(packId, data)
  }
  return null
}

export async function removeCjkFontPack(packId: CjkFontPackId): Promise<void> {
  const spec = getCjkFontPackSpec(packId)
  packBytesMemory.delete(spec.id)
  if (typeof document !== 'undefined') {
    const docFaces = injectedPackFaces.get(document)
    const activeFace = docFaces?.get(spec.id)
    if (activeFace && document.fonts) {
      document.fonts.delete(activeFace)
      docFaces?.delete(spec.id)
    }
  }
  if (isTauri()) {
    try {
      const { exists, remove } = await import('@tauri-apps/plugin-fs')
      const { path } = await tauriPackPath(spec.file)
      if (await exists(path)) await remove(path)
    } catch {
      /* ignore missing file */
    }
  } else {
    await idbDelete(spec.id).catch(() => {})
  }
}

export async function injectInstalledCjkPacksIntoDoc(doc: Document): Promise<void> {
  const win = doc.defaultView as (Window & { FontFace?: typeof FontFace }) | null
  if (!win?.FontFace || !doc.fonts) return
  const installed = await listInstalledCjkPacks()
  if (!installed.length) return
  let loadedMap = injectedPackFaces.get(doc)
  if (!loadedMap) {
    loadedMap = new Map()
    injectedPackFaces.set(doc, loadedMap)
  }
  for (const packId of installed) {
    if (loadedMap.has(packId)) continue
    const spec = getCjkFontPackSpec(packId)
    // SHA-256 is verified once on disk/IDB load inside readInstalledPackBytes (or at install time).
    const bytes = await readInstalledPackBytes(packId)
    if (!bytes) continue
    const face = new win.FontFace(spec.family, bytes.slice(0), {
      style: 'normal',
      weight: spec.weightRange,
    })
    await face.load()
    doc.fonts.add(face)
    loadedMap.set(packId, face)
  }
}
