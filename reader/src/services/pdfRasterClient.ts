import { onyxNativeAccelerator, type OnyxNativePdfInfo } from './onyxNativeAccelerator.ts'
import type { MarginCropBox } from './pdfMarginCrop.ts'
import type { PdmLink, PdmOutline, PdmPage, PdfSearchHit, TextModel } from './pdfGeometry.ts'

export interface PdfRasterResult { bitmap: ImageBitmap; renderer: string }
export interface PdfTileRect { x: number; y: number; w: number; h: number }
export interface PdfRasterRequest { page: number; width: number; height: number; renderer: string; tileRect?: PdfTileRect }
export interface PdfOpenInfo { pageCount: number; pageDims: PdmPage[]; pdfVersion: string }

type Job =
  | { kind: 'render'; id: number; revision: number; request: PdfRasterRequest; priority: number; resolve: (result: PdfRasterResult) => void; reject: (error: Error) => void }
  | { kind: 'detectCrop'; id: number; revision: number; page: number; width: number; priority: number; resolve: (crop: MarginCropBox) => void; reject: (error: Error) => void }
  | { kind: 'meta'; id: number; revision: number; priority: number; resolve: (info: { pageCount: number; pageDims: PdmPage[]; title: string; author: string; pdfVersion?: string; info?: Record<string, string> }) => void; reject: (error: Error) => void }
  | { kind: 'textModel'; id: number; revision: number; page: number; priority: number; resolve: (model: TextModel) => void; reject: (error: Error) => void }
  | { kind: 'links'; id: number; revision: number; page: number; priority: number; resolve: (links: PdmLink[]) => void; reject: (error: Error) => void }
  | { kind: 'outline'; id: number; revision: number; priority: number; resolve: (outline: PdmOutline[]) => void; reject: (error: Error) => void }
  | { kind: 'search'; id: number; revision: number; query: string; limit: number; priority: number; resolve: (hits: PdfSearchHit[]) => void; reject: (error: Error) => void }
  | { kind: 'exportAnnotatedPdf'; id: number; revision: number; annotations: Array<{ page: number; rects: Array<{ x: number; y: number; w: number; h: number }>; color?: string; note?: string }>; inkEntries: Array<{ page: number; strokes: Array<{ width: number; points: Array<{ x: number; y: number }> }> }>; priority: number; resolve: (bytes: Uint8Array) => void; reject: (error: Error) => void }

let nextSession = 0
const cancelled = () => new DOMException('Obsolete PDF raster', 'AbortError')

/** One non-preemptible MuPDF WASM owner; at most eight waiting requests. */
export class PdfRasterClient {
  readonly session = ++nextSession
  private worker: Worker | null = null
  private queue: Job[] = []
  private active: Job | null = null
  private delivering = false
  private revision = 0
  private id = 0
  private ready = false
  private closed = false
  private failure: Error | null = null
  private restarts = 0
  private timer: ReturnType<typeof setTimeout> | undefined
  private blob: Blob
  private sourceUrl = ''
  private factory: () => Worker
  private deadline: number
  private nativeBookRelPath = ''

  constructor(
    blob: Blob,
    factory = () => new Worker(new URL('./pdfRaster.worker.ts', import.meta.url), { type: 'module' }),
    deadline = 20_000,
    sourceUrl = '',
  ) {
    this.blob = blob
    this.sourceUrl = sourceUrl
    this.factory = factory
    this.deadline = deadline
  }

  setNativeBookPath(bookRelPath: string): OnyxNativePdfInfo | null {
    this.nativeBookRelPath = bookRelPath.trim()
    if (!this.nativeBookRelPath) return null
    return onyxNativeAccelerator.openNativePdfInfo(this.nativeBookRelPath)
  }

  renderNativeDataUrl(page: number, width: number, height: number): string {
    if (!this.nativeBookRelPath) return ''
    return onyxNativeAccelerator.renderNativePdfPage(this.nativeBookRelPath, page, width, height)
  }

  warm(): void {
    if (!this.closed && !this.failure && !this.worker) this.pump()
  }

  setRevision(revision: number) {
    if (this.revision === revision) return
    this.revision = revision
    for (const job of this.queue.splice(0)) job.reject(cancelled())
  }

  private enqueue<T>(job: Job): Promise<T> {
    if (this.closed) return Promise.reject(new Error('PDF raster client closed'))
    if (this.failure) return Promise.reject(this.failure)
    if (job.revision !== this.revision) return Promise.reject(cancelled())
    return new Promise<T>((resolve, reject) => {
      const mutable = job as unknown as { resolve: (value: T) => void; reject: (error: Error) => void }
      mutable.resolve = resolve
      mutable.reject = reject
      if (this.queue.length >= 8) {
        if (job.priority > 0) { reject(cancelled()); return }
        this.queue.pop()!.reject(cancelled())
      }
      this.queue.push(job)
      this.queue.sort((a, b) => a.priority - b.priority || a.id - b.id)
      this.pump()
    })
  }

  render(request: PdfRasterRequest, revision: number, priority = 0): Promise<PdfRasterResult> {
    return this.enqueue({ kind: 'render', id: ++this.id, revision, request, priority, resolve: () => {}, reject: () => {} })
  }

  detectCrop(page: number, revision: number, width = 360, priority = 0): Promise<MarginCropBox> {
    return this.enqueue({ kind: 'detectCrop', id: ++this.id, revision, page, width, priority, resolve: () => {}, reject: () => {} })
  }

  getMeta(): Promise<{ pageCount: number; pageDims: PdmPage[]; title: string; author: string; pdfVersion?: string; info?: Record<string, string> }> {
    return this.enqueue({ kind: 'meta', id: ++this.id, revision: this.revision, priority: 0, resolve: () => {}, reject: () => {} })
  }

  getTextModel(page: number, revision = this.revision, priority = 0): Promise<TextModel> {
    return this.enqueue({ kind: 'textModel', id: ++this.id, revision, page, priority, resolve: () => {}, reject: () => {} })
  }

  getLinks(page: number, revision = this.revision, priority = 1): Promise<PdmLink[]> {
    return this.enqueue({ kind: 'links', id: ++this.id, revision, page, priority, resolve: () => {}, reject: () => {} })
  }

  getOutline(): Promise<PdmOutline[]> {
    return this.enqueue({ kind: 'outline', id: ++this.id, revision: this.revision, priority: 1, resolve: () => {}, reject: () => {} })
  }

  search(query: string, limit = 500): Promise<PdfSearchHit[]> {
    return this.enqueue({ kind: 'search', id: ++this.id, revision: this.revision, query, limit, priority: 0, resolve: () => {}, reject: () => {} })
  }

  exportAnnotatedPdf(
    annotations: Array<{ page: number; rects: Array<{ x: number; y: number; w: number; h: number }>; color?: string; note?: string }>,
    inkEntries: Array<{ page: number; strokes: Array<{ width: number; points: Array<{ x: number; y: number }> }> }>,
  ): Promise<Uint8Array> {
    return this.enqueue({ kind: 'exportAnnotatedPdf', id: ++this.id, revision: this.revision, annotations, inkEntries, priority: 0, resolve: () => {}, reject: () => {} })
  }

  private arm() {
    clearTimeout(this.timer)
    this.timer = setTimeout(() => {
      const error = new Error('PDF worker deadline exceeded')
      this.fail(error, this.restarts++ < 1)
    }, this.deadline)
  }

  private pump() {
    if (this.closed || this.failure || this.active || this.delivering) return
    if (!this.worker) {
      try {
        const worker = this.factory()
        this.worker = worker
        worker.onerror = event => { event.preventDefault(); if (this.worker === worker) this.fail(new Error(`PDF worker error: ${event.message}`)) }
        worker.onmessageerror = () => { if (this.worker === worker) this.fail(new Error('PDF worker message decoding failed')) }
        worker.onmessage = ({ data }) => {
          if (this.worker !== worker || data.session !== this.session || this.closed) { data.bitmap?.close(); return }
          if (data.id === 0 && !this.ready) {
            clearTimeout(this.timer)
            if (data.error) { this.fail(new Error(data.error)); return }
            this.ready = true
            this.pump()
            return
          }
          const job = this.active
          if (!job || job.id !== data.id || job.revision !== data.revision) { data.bitmap?.close(); return }
          clearTimeout(this.timer)
          this.active = null
          this.delivering = true
          if (data.error) job.reject(new Error(data.error))
          else if (job.revision !== this.revision) { data.bitmap?.close(); job.reject(cancelled()) }
          else if (job.kind === 'detectCrop') {
            if (!data.crop) job.reject(new Error('PDF worker returned no crop'))
            else job.resolve(data.crop)
          } else if (job.kind === 'meta') {
            job.resolve({ pageCount: data.pageCount, pageDims: data.pageDims, title: data.title ?? '', author: data.author ?? '', pdfVersion: data.pdfVersion ?? '', info: data.info ?? {} })
          } else if (job.kind === 'textModel') {
            job.resolve(data.model)
          } else if (job.kind === 'links') {
            job.resolve(data.links ?? [])
          } else if (job.kind === 'outline') {
            job.resolve(data.outline ?? [])
          } else if (job.kind === 'search') {
            job.resolve(data.hits ?? [])
          } else if (job.kind === 'exportAnnotatedPdf') {
            job.resolve(data.bytes)
          } else if (!data.bitmap) {
            job.reject(new Error('PDF worker returned no bitmap'))
          } else {
            job.resolve({ bitmap: data.bitmap, renderer: data.renderer })
          }
          queueMicrotask(() => { this.delivering = false; this.pump() })
        }
        this.arm()
        worker.postMessage(
          this.sourceUrl
            ? { kind: 'open', session: this.session, revision: this.revision, id: 0, url: this.sourceUrl }
            : { kind: 'open', session: this.session, revision: this.revision, id: 0, blob: this.blob },
        )
      } catch (error) {
        this.fail(new Error(`PDF Worker unavailable: ${error instanceof Error ? error.message : error}`))
      }
      return
    }
    if (!this.ready) return
    const job = this.queue.shift()
    if (!job) return
    this.active = job
    this.arm()
    try {
      if (job.kind === 'detectCrop') {
        this.worker.postMessage({ kind: 'detectCrop', session: this.session, revision: job.revision, id: job.id, page: job.page, width: job.width })
      } else if (job.kind === 'meta' || job.kind === 'outline') {
        this.worker.postMessage({ kind: job.kind, session: this.session, revision: job.revision, id: job.id })
      } else if (job.kind === 'textModel' || job.kind === 'links') {
        this.worker.postMessage({ kind: job.kind, session: this.session, revision: job.revision, id: job.id, page: job.page })
      } else if (job.kind === 'search') {
        this.worker.postMessage({ kind: 'search', session: this.session, revision: job.revision, id: job.id, query: job.query, limit: job.limit })
      } else if (job.kind === 'exportAnnotatedPdf') {
        this.worker.postMessage({ kind: 'exportAnnotatedPdf', session: this.session, revision: job.revision, id: job.id, annotations: job.annotations, inkEntries: job.inkEntries })
      } else {
        this.worker.postMessage({ kind: 'render', session: this.session, revision: job.revision, id: job.id, ...job.request })
      }
    } catch (error) {
      this.fail(error instanceof Error ? error : new Error(String(error)))
    }
  }

  private fail(error: Error, reopen = false) {
    clearTimeout(this.timer)
    this.worker?.terminate()
    this.worker = null
    this.ready = false
    this.active?.reject(error)
    this.active = null
    for (const job of this.queue.splice(0)) job.reject(error)
    if (!reopen) this.failure = error
  }

  close() {
    this.closed = true
    this.fail(new Error('PDF raster client closed'))
    this.blob = new Blob()
  }
}
