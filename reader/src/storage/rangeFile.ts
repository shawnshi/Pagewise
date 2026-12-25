/**
 * Zero-spool byte-range file adapter (`pagewise-book://`) for large EPUB/MOBI/PDF files (D2.1).
 *
 * Exposes a Blob/File-compatible interface (`size`, `name`, `type`, `slice(start, end)`, `arrayBuffer()`)
 * backed by an HTTP 206 Range endpoint and a bounded 4 MiB LRU cache of 256 KiB blocks so foliate-js
 * reads only the 64 KB ZIP central directory + active chapter without copying the entire file into RAM.
 */
const PAGE_SIZE = 256 * 1024
const MAX_CACHED_PAGES = 16 // 4 MiB total RAM ceiling

export function bookStreamLocalUrl(relPath: string): string {
  const clean = relPath.replace(/^\/+/, '')
  return `http://pagewise-book.localhost/local/${clean.split('/').map(encodeURIComponent).join('/')}`
}

export function bookStreamSafUrl(folderId: string, documentId: string): string {
  return `http://pagewise-book.localhost/saf/${encodeURIComponent(folderId)}/${encodeURIComponent(documentId)}`
}

/**
 * Query-parameter slice URL avoiding Android WebView's Chromium double-skip bug
 * when `shouldInterceptRequest` receives a `Range` header and returns a pre-sliced stream.
 */
export function bookStreamSliceUrl(url: string, offset: number, length: number): string {
  const sep = url.includes('?') ? '&' : '?'
  return `${url}${sep}offset=${Math.max(0, Math.floor(offset))}&length=${Math.max(1, Math.floor(length))}`
}

export async function probeBookStreamSize(url: string): Promise<number | null> {
  try {
    const res = await fetch(url, { method: 'HEAD' })
    if (!res.ok) return null
    const xSize = res.headers.get('x-pagewise-size')
    if (xSize && /^\d+$/.test(xSize)) return Number(xSize)
    const cr = res.headers.get('content-range')
    if (cr) {
      const m = /\/(\d+)$/.exec(cr)
      if (m) return Number(m[1])
    }
    const cl = res.headers.get('content-length')
    if (cl && /^\d+$/.test(cl)) return Number(cl)
    return null
  } catch {
    return null
  }
}

class RangeSlice {
  private readonly file: RangeBackedFile
  private readonly start: number
  private readonly end: number
  readonly size: number
  readonly type: string

  constructor(file: RangeBackedFile, start: number, end: number, type = '') {
    this.file = file
    this.start = start
    this.end = end
    this.size = Math.max(0, end - start)
    this.type = type
  }

  slice(start = 0, end = this.size, contentType = ''): RangeSlice {
    const normStart = start < 0 ? Math.max(this.size + start, 0) : Math.min(start, this.size)
    const normEnd = end < 0 ? Math.max(this.size + end, 0) : Math.min(end, this.size)
    return new RangeSlice(this.file, this.start + normStart, this.start + Math.max(normStart, normEnd), contentType)
  }

  async arrayBuffer(): Promise<ArrayBuffer> {
    if (this.size === 0) return new ArrayBuffer(0)
    const bytes = await this.file.readBytes(this.start, this.end)
    return bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength) as ArrayBuffer
  }

  async text(): Promise<string> {
    return new TextDecoder().decode(await this.arrayBuffer())
  }
}

export class RangeBackedFile {
  readonly url: string
  readonly size: number
  readonly name: string
  readonly type: string
  readonly lastModified: number
  private cache = new Map<number, Uint8Array>()
  private inflight = new Map<number, Promise<Uint8Array>>()

  constructor(url: string, size: number, name: string, type = 'application/octet-stream', lastModified = 0) {
    this.url = url
    this.size = Math.max(0, size)
    this.name = name
    this.type = type
    this.lastModified = lastModified
  }

  slice(start = 0, end = this.size, contentType = ''): RangeSlice {
    const normStart = start < 0 ? Math.max(this.size + start, 0) : Math.min(start, this.size)
    const normEnd = end < 0 ? Math.max(this.size + end, 0) : Math.min(end, this.size)
    return new RangeSlice(this, normStart, Math.max(normStart, normEnd), contentType)
  }

  async arrayBuffer(): Promise<ArrayBuffer> {
    if (this.size === 0) return new ArrayBuffer(0)
    const bytes = await this.readBytes(0, this.size)
    return bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength) as ArrayBuffer
  }

  async text(): Promise<string> {
    return new TextDecoder().decode(await this.arrayBuffer())
  }

  async readBytes(start: number, end: number): Promise<Uint8Array> {
    const clampedStart = Math.max(0, Math.min(start, this.size))
    const clampedEnd = Math.max(clampedStart, Math.min(end, this.size))
    const len = clampedEnd - clampedStart
    if (len === 0) return new Uint8Array(0)

    const out = new Uint8Array(len)
    let written = 0
    const firstPage = Math.floor(clampedStart / PAGE_SIZE)
    const lastPage = Math.floor((clampedEnd - 1) / PAGE_SIZE)
    for (let page = firstPage; page <= lastPage; page++) {
      const pageBytes = await this.fetchPage(page)
      const pageStart = page * PAGE_SIZE
      const copyFrom = Math.max(0, clampedStart - pageStart)
      const copyTo = Math.min(pageBytes.byteLength, clampedEnd - pageStart)
      if (copyTo > copyFrom) {
        out.set(pageBytes.subarray(copyFrom, copyTo), written)
        written += copyTo - copyFrom
      }
    }
    return written === len ? out : out.subarray(0, written)
  }

  private async fetchPage(pageIndex: number): Promise<Uint8Array> {
    const hit = this.cache.get(pageIndex)
    if (hit) {
      this.cache.delete(pageIndex)
      this.cache.set(pageIndex, hit)
      return hit
    }
    const existing = this.inflight.get(pageIndex)
    if (existing) return existing

    const start = pageIndex * PAGE_SIZE
    const end = Math.min(this.size - 1, start + PAGE_SIZE - 1)
    const length = end - start + 1
    const promise = (async () => {
      const res = await fetch(bookStreamSliceUrl(this.url, start, length))
      if (!res.ok && res.status !== 206) {
        throw new Error(`Range read failed: HTTP ${res.status}`)
      }
      const bytes = new Uint8Array(await res.arrayBuffer())
      this.cache.set(pageIndex, bytes)
      while (this.cache.size > MAX_CACHED_PAGES) {
        const oldest = this.cache.keys().next().value
        if (oldest !== undefined) this.cache.delete(oldest)
      }
      return bytes
    })().finally(() => {
      this.inflight.delete(pageIndex)
    })

    this.inflight.set(pageIndex, promise)
    return promise
  }
}
