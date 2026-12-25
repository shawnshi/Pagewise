import { isFoliateNative, isTextLike, detectFormat } from './format'
import { makeFoliateBook } from './foliateBook'
import type { BookFormat, NewBookMeta } from '../storage/types'

type ParsedMetadata = Pick<NewBookMeta, 'title' | 'author' | 'tags' | 'description' | 'language' | 'publisher' | 'publicationDate'> & { cover?: Blob }

/** Foliate contributors can contain localized name maps as well as strings. */
function metadataText(value: unknown): string {
  if (typeof value === 'string') return value.trim()
  if (Array.isArray(value)) return value.map(metadataText).filter(Boolean).join(', ')
  if (!value || typeof value !== 'object') return ''
  const record = value as Record<string, unknown>
  if ('name' in record) return metadataText(record.name)
  if ('value' in record) return metadataText(record.value)
  // Language maps are the remaining form emitted by Foliate's EPUB parser.
  return Object.values(record).filter(v => typeof v === 'string').map(v => v.trim()).filter(Boolean).join(', ')
}

export function normalizeBibliographicMetadata(meta: Record<string, unknown>) {
  const subjects = Array.isArray(meta.subject) ? meta.subject : meta.subject == null ? [] : [meta.subject]
  return {
    title: metadataText(meta.title),
    author: metadataText(meta.author),
    description: metadataText(meta.description) || undefined,
    language: metadataText(meta.language) || undefined,
    publisher: metadataText(meta.publisher) || undefined,
    // Do not parse via Date: that invents month/day/timezone for partial dates.
    publicationDate: typeof meta.published === 'string' ? meta.published.trim() || undefined : undefined,
    tags: [...new Set(subjects.map(metadataText).filter(Boolean))],
  }
}

export async function readBookMetadata(file: File, format: BookFormat | null = detectFormat(file.name)): Promise<ParsedMetadata> {
  if (!format) throw new Error('不支持的格式')
  const base = { title: file.name.replace(/\.[^.]+$/, ''), author: '', tags: [] as string[] }
  if (isFoliateNative(format)) {
    const book = await makeFoliateBook(file)
    try {
      const metadata = normalizeBibliographicMetadata(book.metadata ?? {})
      let cover: Blob | undefined
      try { cover = (await book.getCover?.()) ?? undefined } catch { /* Optional cover failure must not discard valid bibliography. */ }
      return { ...metadata, title: metadata.title || base.title, cover }
    } finally {
      book.destroy?.()
    }
  }
  if (format === 'pdf') {
    const { initMupdf } = await import('./mupdf')
    const mupdf = await initMupdf()
    const doc = mupdf.Document.openDocument(await file.arrayBuffer(), 'application/pdf')
    try {
      let cover: Blob | undefined
      if (doc.countPages() > 0) {
        const page = doc.loadPage(0)
        let pixmap: ReturnType<typeof page.toPixmap> | undefined
        try {
          const b = page.getBounds()
          const bw = Math.max(1, b[2] - b[0])
          const bh = Math.max(1, b[3] - b[1])
          const scale = 0.6
          const w = Math.max(1, Math.round(bw * scale))
          const h = Math.max(1, Math.round(bh * scale))
          const ctm = mupdf.Matrix.concat(mupdf.Matrix.translate(-b[0], -b[1]), mupdf.Matrix.scale(w / bw, h / bh))
          pixmap = new mupdf.Pixmap(mupdf.ColorSpace.DeviceRGB, [0, 0, w, h], true)
          pixmap.clear(255)
          const device = new mupdf.DrawDevice(mupdf.Matrix.identity, pixmap)
          try {
            page.run(device, ctm)
            device.close()
          } finally {
            device.destroy()
          }
          const pixels = pixmap.getPixels()
          const rgba = new Uint8ClampedArray(pixels.buffer as ArrayBuffer, pixels.byteOffset, pixels.byteLength)
          const img = new ImageData(new Uint8ClampedArray(rgba), w, h)
          const canvas = document.createElement('canvas')
          canvas.width = w
          canvas.height = h
          canvas.getContext('2d')!.putImageData(img, 0, 0)
          cover = await new Promise<Blob | undefined>(resolve =>
            canvas.toBlob(blob => resolve(blob ?? undefined), 'image/jpeg', 0.8))
        } finally {
          pixmap?.destroy()
          page.destroy()
        }
      }
      // PDF CreationDate is a file creation timestamp, not a publication date.
      return {
        ...base,
        title: doc.getMetaData('info:Title') || base.title,
        author: doc.getMetaData('info:Author') || '',
        cover,
      }
    } finally {
      doc.destroy()
    }
  }
  if (isTextLike(format)) {
    const { readTextTitle } = await import('./textToEpub')
    const title = await readTextTitle(file, file.name, format as 'txt' | 'md')
    return { ...base, title }
  }
  throw new Error('不支持的格式')
}
