/**
 * Route P1: Unified Single-Engine MuPDF Web Worker.
 * Owns ALL PDF decoding, tiled viewport rendering, low-res white margin detection,
 * structured text geometry, link/outline extraction, off-main-thread search,
 * and real PDF /Annots (Highlight + Ink) export with zero @embedpdf/pdfium WASM.
 */
import { initMupdf } from './mupdf'
import { detectWhiteMarginBox } from './pdfMarginCrop'
import { buildLines, rangeRects, type PdmLink, type PdmOutline, type PdmPage, type TextModel } from './pdfGeometry'
import type { Document, DrawDevice, Page, PDFDocument, Pixmap } from 'mupdf'

type OutlineNode = NonNullable<ReturnType<Document['loadOutline']>>[number]

let mupdfMod: Awaited<ReturnType<typeof initMupdf>> | null = null
let mupdfDoc: Document | null = null
let activeSession = 0
let activePdfVersion = ''

const host = self as unknown as {
  onmessage: ((event: MessageEvent) => void) | null
  postMessage: (message: unknown, transfer?: Transferable[]) => void
}

async function ensureMupdf() {
  if (!mupdfMod) mupdfMod = await initMupdf()
  return mupdfMod
}

function getPageDims(doc: Document): PdmPage[] {
  const count = doc.countPages()
  const dims: PdmPage[] = new Array(count)
  for (let i = 0; i < count; i++) {
    const page = doc.loadPage(i)
    try {
      const b = page.getBounds()
      dims[i] = { w: Math.max(1, b[2] - b[0]), h: Math.max(1, b[3] - b[1]) }
    } finally {
      page.destroy()
    }
  }
  return dims
}

function extractTextModel(page: Page): TextModel {
  const bounds = page.getBounds()
  const ox = bounds[0]
  const oy = bounds[1]
  const stext = page.toStructuredText('preserve-whitespace,preserve-spans')
  const codes: number[] = []
  const boxes: number[] = []
  const sizes: number[] = []
  try {
    stext.walk({
      beginLine() {},
      onChar(c, _origin, _font, size, quad) {
        const cp = c.codePointAt(0)
        if (cp === undefined) return
        const x0 = Math.min(quad[0], quad[2], quad[4], quad[6]) - ox
        const y0 = Math.min(quad[1], quad[3], quad[5], quad[7]) - oy
        const x1 = Math.max(quad[0], quad[2], quad[4], quad[6]) - ox
        const y1 = Math.max(quad[1], quad[3], quad[5], quad[7]) - oy
        codes.push(cp)
        boxes.push(x0, y0, Math.max(0, x1 - x0), Math.max(0, y1 - y0))
        sizes.push(size > 0 ? size : Math.max(0, y1 - y0))
      },
      endLine() {
        if (codes.length && codes[codes.length - 1] !== 10) {
          codes.push(10)
          boxes.push(0, 0, 0, 0)
          sizes.push(0)
        }
      },
    })
  } finally {
    stext.destroy()
  }
  const codesArr = Uint32Array.from(codes)
  const boxesArr = Float32Array.from(boxes)
  const sizesArr = Float32Array.from(sizes)
  return {
    count: codesArr.length,
    codes: codesArr,
    boxes: boxesArr,
    sizes: sizesArr,
    lines: buildLines(codesArr, boxesArr),
  }
}

function extractLinks(doc: Document, page: Page): PdmLink[] {
  const bounds = page.getBounds()
  const ox = bounds[0]
  const oy = bounds[1]
  const out: PdmLink[] = []
  const links = page.getLinks()
  for (const ln of links) {
    try {
      const r = ln.getBounds()
      const item: PdmLink = {
        x: Math.min(r[0], r[2]) - ox,
        y: Math.min(r[1], r[3]) - oy,
        w: Math.abs(r[2] - r[0]),
        h: Math.abs(r[3] - r[1]),
      }
      if (ln.isExternal()) {
        item.url = ln.getURI()
      } else {
        const dest = doc.resolveLinkDestination(ln)
        if (dest && dest.page >= 0) {
          item.destPage = dest.page
          if (Number.isFinite(dest.y)) item.destY = Math.max(0, dest.y)
        }
      }
      if (item.url || item.destPage != null) out.push(item)
    } catch {
      // Ignore malformed link entries
    } finally {
      ln.destroy()
    }
  }
  return out
}

function convertOutline(doc: Document, items: OutlineNode[] | null): PdmOutline[] {
  if (!items || !items.length) return []
  const out: PdmOutline[] = []
  for (const it of items) {
    const node: PdmOutline = {
      title: String(it.title ?? ''),
      children: convertOutline(doc, it.down ?? null),
    }
    if (typeof it.page === 'number' && it.page >= 0) {
      node.page = it.page
    }
    if (it.uri) {
      try {
        const dest = doc.resolveLinkDestination(it.uri)
        if (dest && dest.page >= 0) {
          node.page = dest.page
          if (Number.isFinite(dest.y)) node.y = Math.max(0, dest.y)
        }
      } catch {
        // Keep outline item without destination
      }
    }
    out.push(node)
  }
  return out
}

const STREAM_CHUNK_BYTES = 2 * 1024 * 1024

async function fetchUrlRangeBuffer(url: string): Promise<ArrayBuffer> {
  const probe = await fetch(url, { method: 'HEAD' })
  if (!probe.ok) throw new Error(`Failed to stat PDF stream: HTTP ${probe.status}`)
  let total = 0
  const xSize = probe.headers.get('x-pagewise-size')
  if (xSize && /^\d+$/.test(xSize)) {
    total = Number(xSize)
  } else {
    const cr = probe.headers.get('content-range')
    const crMatch = cr ? /\/(\d+)$/.exec(cr) : null
    if (crMatch) {
      total = Number(crMatch[1])
    } else {
      const cl = probe.headers.get('content-length')
      if (cl && /^\d+$/.test(cl)) total = Number(cl)
    }
  }
  if (!Number.isFinite(total) || total <= 0) {
    const fallback = await fetch(url)
    if (!fallback.ok) throw new Error(`Failed to load PDF stream: HTTP ${fallback.status}`)
    return fallback.arrayBuffer()
  }
  const out = new Uint8Array(total)
  let offset = 0
  while (offset < total) {
    const len = Math.min(STREAM_CHUNK_BYTES, total - offset)
    const sep = url.includes('?') ? '&' : '?'
    const sliceUrl = `${url}${sep}offset=${offset}&length=${len}`
    const res = await fetch(sliceUrl)
    if (!res.ok && res.status !== 206) {
      throw new Error(`Failed to read PDF stream slice ${offset}+${len}: HTTP ${res.status}`)
    }
    const chunk = new Uint8Array(await res.arrayBuffer())
    if (!chunk.byteLength) throw new Error(`Unexpected empty PDF stream chunk at offset ${offset}`)
    const copyLen = Math.min(chunk.byteLength, total - offset)
    out.set(chunk.subarray(0, copyLen), offset)
    offset += copyLen
  }
  return out.buffer
}

function hexToRgb01(hex: string): [number, number, number] {
  const clean = hex.replace('#', '')
  if (clean.length === 6) {
    const r = parseInt(clean.slice(0, 2), 16) / 255
    const g = parseInt(clean.slice(2, 4), 16) / 255
    const b = parseInt(clean.slice(4, 6), 16) / 255
    if (Number.isFinite(r) && Number.isFinite(g) && Number.isFinite(b)) return [r, g, b]
  }
  return [1, 0.92, 0.45]
}

host.onmessage = async ({ data: request }) => {
  const { session, revision, id } = request
  const reply = { session, revision, id }
  try {
    if (request.kind === 'open') {
      activeSession = session
      mupdfDoc?.destroy?.()
      mupdfDoc = null
      const mupdf = await ensureMupdf()
      let bytes: ArrayBuffer | null = request.url
        ? await fetchUrlRangeBuffer(request.url)
        : await request.blob.arrayBuffer()
      if (!bytes) throw new Error('Empty PDF payload')
      const pdfVersion = new TextDecoder('latin1').decode(bytes.slice(0, 16)).match(/%PDF-(\d\.\d)/)?.[1] ?? ''
      activePdfVersion = pdfVersion
      const doc = mupdf.Document.openDocument(bytes, 'application/pdf')
      bytes = null
      mupdfDoc = doc
      const includeInfo = Boolean(request.includeInfo)
      if (includeInfo) {
        const pages = getPageDims(doc)
        host.postMessage({ ...reply, ok: true, pageCount: pages.length, pageDims: pages, pdfVersion })
      } else {
        host.postMessage({ ...reply, ok: true, pdfVersion })
      }
      return
    }

    if (session !== activeSession || !mupdfDoc) throw new Error('PDF worker document closed')
    const doc = mupdfDoc

    if (request.kind === 'meta') {
      const pages = getPageDims(doc)
      const info: Record<string, string> = {}
      for (const tag of ['Title', 'Author', 'Subject', 'Keywords', 'Creator', 'Producer', 'CreationDate', 'ModDate']) {
        const val = doc.getMetaData(`info:${tag}`)
        if (val) info[tag] = val
      }
      host.postMessage({
        ...reply,
        pageCount: pages.length,
        pageDims: pages,
        title: info.Title ?? '',
        author: info.Author ?? '',
        pdfVersion: activePdfVersion,
        info,
      })
      return
    }

    if (request.kind === 'detectCrop') {
      const index = request.page
      const targetWidth = Math.max(120, Math.min(480, Math.round(request.width || 360)))
      if (!Number.isInteger(index) || index < 0) throw new Error('Invalid PDF crop page')
      let page: Page | undefined, pixmap: Pixmap | undefined, device: DrawDevice | undefined
      try {
        const mupdf = await ensureMupdf()
        page = doc.loadPage(index)
        const bounds = page.getBounds()
        const bw = Math.max(1, bounds[2] - bounds[0])
        const bh = Math.max(1, bounds[3] - bounds[1])
        const w = targetWidth
        const h = Math.max(1, Math.min(720, Math.round(w * (bh / bw))))
        const ctm = mupdf.Matrix.concat(mupdf.Matrix.translate(-bounds[0], -bounds[1]), mupdf.Matrix.scale(w / bw, h / bh))
        pixmap = new mupdf.Pixmap(mupdf.ColorSpace.DeviceRGB, [0, 0, w, h], true)
        pixmap.clear(255)
        device = new mupdf.DrawDevice(mupdf.Matrix.identity, pixmap)
        page.run(device, ctm)
        device.close()
        const pixels = pixmap.getPixels()
        const rgba = new Uint8ClampedArray(pixels.buffer as ArrayBuffer, pixels.byteOffset, pixels.byteLength)
        host.postMessage({ ...reply, crop: detectWhiteMarginBox(rgba, w, h) })
      } finally {
        device?.destroy(); pixmap?.destroy(); page?.destroy()
      }
      return
    }

    if (request.kind === 'textModel') {
      const index = request.page
      if (!Number.isInteger(index) || index < 0) throw new Error('Invalid PDF text page')
      const page = doc.loadPage(index)
      try {
        const model = extractTextModel(page)
        host.postMessage(
          { ...reply, model },
          [model.codes.buffer, model.boxes.buffer, model.sizes.buffer],
        )
      } finally {
        page.destroy()
      }
      return
    }

    if (request.kind === 'links') {
      const index = request.page
      const page = doc.loadPage(index)
      try {
        host.postMessage({ ...reply, links: extractLinks(doc, page) })
      } finally {
        page.destroy()
      }
      return
    }

    if (request.kind === 'outline') {
      const raw = doc.loadOutline()
      host.postMessage({ ...reply, outline: convertOutline(doc, raw) })
      return
    }

    if (request.kind === 'search') {
      const needle = String(request.query ?? '').trim()
      const maxHits = Math.max(1, Math.min(2000, Number(request.limit ?? 500)))
      const qLower = needle.normalize('NFKC').toLowerCase()
      const hits: Array<{ page: number; start: number; end: number; excerpt: string; match: string; rects: Array<{ x: number; y: number; w: number; h: number }> }> = []
      if (qLower) {
        const totalPages = doc.countPages()
        for (let i = 0; i < totalPages && hits.length < maxHits; i++) {
          const page = doc.loadPage(i)
          try {
            const stext = page.toStructuredText('preserve-whitespace')
            let plain = ''
            try {
              plain = stext.asText()
            } finally {
              stext.destroy()
            }
            if (!plain.normalize('NFKC').toLowerCase().includes(qLower)) continue
            const model = extractTextModel(page)
            let folded = ''
            const mapOrig: number[] = []
            for (let c = 0; c < model.count; c++) {
              const s = String.fromCodePoint(model.codes[c]).normalize('NFKC').toLowerCase()
              for (let k = 0; k < s.length; k++) {
                folded += s[k]
                mapOrig.push(c)
              }
            }
            let pos = 0
            while (hits.length < maxHits) {
              const idx = folded.indexOf(qLower, pos)
              if (idx < 0) break
              const origStart = mapOrig[idx] ?? 0
              const origEnd = (mapOrig[idx + qLower.length - 1] ?? origStart) + 1
              const excStart = Math.max(0, origStart - 30)
              const excEnd = Math.min(model.count, origEnd + 30)
              let excerpt = ''
              let match = ''
              for (let c = excStart; c < excEnd; c++) {
                const ch = model.codes[c] === 10 || model.codes[c] === 13 ? ' ' : String.fromCodePoint(model.codes[c])
                excerpt += ch
                if (c >= origStart && c < origEnd) match += ch
              }
              hits.push({
                page: i + 1,
                start: origStart,
                end: origEnd,
                excerpt: excerpt.trim(),
                match,
                rects: rangeRects(model, origStart, origEnd),
              })
              pos = idx + qLower.length
            }
          } finally {
            page.destroy()
          }
        }
      }
      host.postMessage({ ...reply, hits })
      return
    }

    if (request.kind === 'exportAnnotatedPdf') {
      const pdf = doc.asPDF() as PDFDocument | null
      if (!pdf) throw new Error('Document is not a mutable PDF')
      const annotations: Array<{ page: number; rects: Array<{ x: number; y: number; w: number; h: number }>; color?: string; note?: string }> = request.annotations ?? []
      const inkEntries: Array<{ page: number; strokes: Array<{ width: number; points: Array<{ x: number; y: number }> }> }> = request.inkEntries ?? []
      const dims = getPageDims(doc)
      for (const ann of annotations) {
        const idx = ann.page - 1
        if (idx < 0 || idx >= dims.length || !ann.rects.length) continue
        const p = pdf.loadPage(idx)
        try {
          const b = p.getBounds()
          const ox = b[0]
          const oy = b[1]
          const annot = p.createAnnotation('Highlight')
          const quads = ann.rects.map(r => [
            ox + r.x, oy + r.y,
            ox + r.x + r.w, oy + r.y,
            ox + r.x, oy + r.y + r.h,
            ox + r.x + r.w, oy + r.y + r.h,
          ] as [number, number, number, number, number, number, number, number])
          annot.setQuadPoints(quads)
          annot.setColor(hexToRgb01(ann.color || '#ffee88'))
          if (ann.note) annot.setContents(ann.note)
          annot.update()
        } finally {
          p.destroy()
        }
      }
      for (const entry of inkEntries) {
        const idx = entry.page - 1
        if (idx < 0 || idx >= dims.length || !entry.strokes.length) continue
        const p = pdf.loadPage(idx)
        try {
          const b = p.getBounds()
          const pw = dims[idx].w
          const ph = dims[idx].h
          for (const st of entry.strokes) {
            if (!st.points.length) continue
            const annot = p.createAnnotation('Ink')
            const pts = st.points.map(pt => [b[0] + pt.x * pw, b[1] + pt.y * ph] as [number, number])
            annot.setInkList([pts])
            annot.setBorderWidth(Math.max(1, Math.min(8, st.width || 2)))
            annot.setColor([0.07, 0.07, 0.07])
            annot.update()
          }
        } finally {
          p.destroy()
        }
      }
      const saved = pdf.saveToBuffer('compress')
      const outBytes = saved.asUint8Array().slice()
      host.postMessage({ ...reply, bytes: outBytes }, [outBytes.buffer])
      return
    }

    // Default: render full page OR tiled viewport crop
    const { page: index, width, height, tileRect } = request
    if (
      !Number.isInteger(index) || index < 0 ||
      !Number.isInteger(width) || !Number.isInteger(height) ||
      width < 1 || height < 1 || width > 8192 || height > 8192 ||
      width * height > 12_000_000
    ) {
      throw new Error('Invalid PDF raster dimensions')
    }
    let page: Page | undefined, pixmap: Pixmap | undefined, device: DrawDevice | undefined
    try {
      const mupdf = await ensureMupdf()
      page = doc.loadPage(index)
      const bounds = page.getBounds()
      const bw = Math.max(1, bounds[2] - bounds[0])
      const bh = Math.max(1, bounds[3] - bounds[1])
      let ctm
      if (tileRect && tileRect.w > 0 && tileRect.h > 0) {
        ctm = mupdf.Matrix.concat(
          mupdf.Matrix.translate(-(bounds[0] + tileRect.x), -(bounds[1] + tileRect.y)),
          mupdf.Matrix.scale(width / tileRect.w, height / tileRect.h),
        )
      } else {
        ctm = mupdf.Matrix.concat(
          mupdf.Matrix.translate(-bounds[0], -bounds[1]),
          mupdf.Matrix.scale(width / bw, height / bh),
        )
      }
      pixmap = new mupdf.Pixmap(mupdf.ColorSpace.DeviceRGB, [0, 0, width, height], true)
      pixmap.clear(255)
      device = new mupdf.DrawDevice(mupdf.Matrix.identity, pixmap)
      page.run(device, ctm)
      device.close()
      if (pixmap.getStride() !== width * 4) throw new Error('Unexpected PDF pixmap stride')
      const canvas = new OffscreenCanvas(width, height)
      const pixels = pixmap.getPixels()
      if (!(pixels.buffer instanceof ArrayBuffer)) throw new Error('Unexpected shared PDF pixel heap')
      const rgba = new Uint8ClampedArray(pixels.buffer, pixels.byteOffset, pixels.byteLength)
      canvas.getContext('2d', { alpha: false })!.putImageData(new ImageData(rgba, width, height), 0, 0)
      const bitmap = canvas.transferToImageBitmap()
      canvas.width = canvas.height = 0
      host.postMessage({ ...reply, bitmap, renderer: 'mupdf' }, [bitmap])
    } finally {
      device?.destroy(); pixmap?.destroy(); page?.destroy()
    }
  } catch (error) {
    host.postMessage({ ...reply, error: error instanceof Error ? error.message : String(error) })
  }
}
