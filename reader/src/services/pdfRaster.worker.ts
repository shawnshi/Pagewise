import { PdfiumDoc } from './pdfium'
import { initMupdf } from './mupdf'
import { detectWhiteMarginBox } from './pdfMarginCrop'
import type { Document, Page, Pixmap, DrawDevice } from 'mupdf'

// Only this owner touches raster WASM and pixel upload; the UI retains PDFium geometry.
let pdfium: PdfiumDoc | null = null
let mupdfDoc: Document | null = null
let bytes: ArrayBuffer | null = null
let mupdfFailed = false
let activeSession = 0
// SAFETY: Vite instantiates this module only as a dedicated Worker, never a Window.
const host = self as unknown as { onmessage: ((event: MessageEvent) => void) | null; postMessage: (message: unknown, transfer?: Transferable[]) => void }
host.onmessage = async ({ data: request }) => {
  const { session, revision, id } = request
  const reply = { session, revision, id }
  try {
    if (request.kind === 'open') {
      activeSession = session
      bytes = await request.blob.arrayBuffer()
      mupdfDoc?.destroy?.()
      mupdfDoc = null
      mupdfFailed = false
      pdfium?.close?.()
      pdfium = null
      host.postMessage({ ...reply, ok: true })
      return
    }
    if (session !== activeSession || (!bytes && !mupdfDoc && !pdfium)) throw new Error('PDF worker document closed')
    if (request.kind === 'detectCrop') {
      const index = request.page
      const targetWidth = Math.max(120, Math.min(480, Math.round(request.width || 360)))
      if (!Number.isInteger(index) || index < 0) throw new Error('Invalid PDF crop page')
      let page: Page | undefined, pixmap: Pixmap | undefined, device: DrawDevice | undefined
      try {
        const mupdf = await initMupdf()
        if (!mupdfDoc && bytes) {
          mupdfDoc = mupdf.Document.openDocument(bytes, 'application/pdf')
        }
        if (!mupdfDoc) throw new Error('MuPDF document unavailable')
        page = mupdfDoc.loadPage(index)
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
        if (pixmap.getStride() !== w * 4) throw new Error('Unexpected PDF crop pixmap stride')
        const pixels = pixmap.getPixels()
        if (!(pixels.buffer instanceof ArrayBuffer)) throw new Error('Unexpected shared PDF pixel heap')
        const rgba = new Uint8ClampedArray(pixels.buffer, pixels.byteOffset, pixels.byteLength)
        const crop = detectWhiteMarginBox(rgba, w, h)
        host.postMessage({ ...reply, crop })
      } catch (err) {
        mupdfFailed = true
        throw err
      } finally {
        device?.destroy(); pixmap?.destroy(); page?.destroy()
      }
      return
    }
    const { page: index, width, height, renderer } = request
    if (!Number.isInteger(index) || index < 0 || !Number.isInteger(width) || !Number.isInteger(height) || width < 1 || height < 1 || width > 8192 || height > 8192 || width * height > 12_000_000) throw new Error('Invalid PDF raster dimensions')
    let image: ImageData | undefined
    let actual = renderer
    if (renderer === 'mupdf') {
      let page: Page | undefined, pixmap: Pixmap | undefined, device: DrawDevice | undefined
      try {
        const mupdf = await initMupdf()
        if (!mupdfDoc && bytes) {
          mupdfDoc = mupdf.Document.openDocument(bytes, 'application/pdf')
        }
        if (!mupdfDoc) throw new Error('MuPDF document unavailable')
        page = mupdfDoc.loadPage(index)
        const bounds = page.getBounds()
        const bw = Math.max(1, bounds[2] - bounds[0])
        const bh = Math.max(1, bounds[3] - bounds[1])
        const ctm = mupdf.Matrix.concat(mupdf.Matrix.translate(-bounds[0], -bounds[1]), mupdf.Matrix.scale(width / bw, height / bh))
        pixmap = new mupdf.Pixmap(mupdf.ColorSpace.DeviceRGB, [0, 0, width, height], true)
        pixmap.clear(255)
        device = new mupdf.DrawDevice(mupdf.Matrix.identity, pixmap)
        page.run(device, ctm)
        device.close()
        if (pixmap.getStride() !== width * 4) throw new Error('Unexpected PDF pixmap stride')
        // The upload completes before pixmap destruction; no detached WASM heap escapes.
        const canvas = new OffscreenCanvas(width, height)
        const pixels = pixmap.getPixels()
        if (!(pixels.buffer instanceof ArrayBuffer)) throw new Error('Unexpected shared PDF pixel heap')
        const rgba = new Uint8ClampedArray(pixels.buffer, pixels.byteOffset, pixels.byteLength)
        canvas.getContext('2d', { alpha: false })!.putImageData(new ImageData(rgba, width, height), 0, 0)
        const bitmap = canvas.transferToImageBitmap()
        canvas.width = canvas.height = 0
        // Safe to drop raw duplicate buffer only after a full MuPDF page render succeeded.
        if (!mupdfFailed) bytes = null
        host.postMessage({ ...reply, bitmap, renderer: actual }, [bitmap])
        return
      } catch (error) {
        // Preserve the existing engine fallback, but never move raster work to the UI.
        mupdfFailed = true
        console.warn('MuPDF worker raster failed; using PDFium worker', error)
        actual = 'pdfium'
      } finally { device?.destroy(); pixmap?.destroy(); page?.destroy() }
    }
    if (!pdfium) {
      if (!bytes) throw new Error('PDF bytes released after MuPDF open; reopen required for PDFium fallback')
      pdfium = await PdfiumDoc.open(bytes)
    }
    image = pdfium.renderToSize(index, width, height)
    const canvas = new OffscreenCanvas(width, height)
    canvas.getContext('2d', { alpha: false })!.putImageData(image, 0, 0)
    const bitmap = canvas.transferToImageBitmap()
    canvas.width = canvas.height = 0
    host.postMessage({ ...reply, bitmap, renderer: actual }, [bitmap])
  } catch (error) {
    host.postMessage({ ...reply, error: error instanceof Error ? error.message : String(error) })
  }
}
