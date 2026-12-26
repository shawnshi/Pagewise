/**
 * Academic & PKM export matrix (D6):
 * - Obsidian Markdown (YAML frontmatter + callouts + deep links)
 * - BibTeX & CSL-JSON
 * - Anki TSV (tab-separated Front / Back / Source tags)
 * - Annotated PDF (delegates real PDF /Annots writing to MuPDF Worker)
 */
import type { AnnotationRec, BookMeta } from '../storage/types'
import { exportBytesToDevice, exportTextToDevice, type ArchiveSaveResult } from './archiveExport'
import type { PdfRasterClient } from './pdfRasterClient'

function safeSlug(title: string): string {
  return (title || 'pagewise-export').replace(/[\\/:*?"<>|]/g, '_').trim().slice(0, 48) || 'pagewise-export'
}

function yearOf(book: BookMeta): string {
  const m = /\b(\d{4})\b/.exec(book.publicationDate || '')
  return m?.[1] ?? ''
}

function citeKeyOf(book: BookMeta): string {
  const author = (book.author || 'anon').split(/[,;、，]/)[0]!.replace(/[^A-Za-z0-9]/g, '').slice(0, 16) || 'book'
  const yr = yearOf(book) || 'nd'
  const titleWord = (book.title || 'work').replace(/[^A-Za-z0-9]/g, '').slice(0, 12) || 'item'
  return `${author}${yr}${titleWord}`
}

export function formatObsidianMarkdown(book: BookMeta, annotations: AnnotationRec[]): string {
  const yaml = [
    '---',
    `title: ${JSON.stringify(book.title)}`,
    `author: ${JSON.stringify(book.author || '')}`,
    book.publisher ? `publisher: ${JSON.stringify(book.publisher)}` : null,
    book.publicationDate ? `date: ${JSON.stringify(book.publicationDate)}` : null,
    `format: ${book.format}`,
    `source: pagewise`,
    `book_id: ${book.id}`,
    `annotation_count: ${annotations.length}`,
    book.tags?.length ? `tags: [${book.tags.map(t => JSON.stringify(t)).join(', ')}]` : null,
    '---',
  ].filter(Boolean).join('\n')

  const body = annotations.map(a => {
    const kindLabel = a.kind === 'bookmark' ? 'bookmark' : 'quote'
    const quoteLines = (a.text || '').trim().split('\n').map(l => `> ${l}`).join('\n')
    const noteLine = a.note?.trim() ? `\n\n> [!note] 批注\n> ${a.note.trim().replace(/\n/g, '\n> ')}` : ''
    const link = a.cfi ? `\n\n*Locator:* \`${a.cfi}\`` : ''
    return `> [!${kindLabel}] ${new Date(a.createdAt).toLocaleDateString()}\n${quoteLines}${noteLine}${link}`
  }).join('\n\n---\n\n')

  return `${yaml}\n\n# ${book.title}\n\n${body}\n`
}

export function formatBibTeX(book: BookMeta): string {
  const key = citeKeyOf(book)
  const yr = yearOf(book)
  const type = book.kind === 'paper' ? 'article' : 'book'
  const fields = [
    `  title = {${book.title}}`,
    book.author ? `  author = {${book.author}}` : null,
    yr ? `  year = {${yr}}` : null,
    book.publisher ? `  publisher = {${book.publisher}}` : null,
    book.language ? `  language = {${book.language}}` : null,
    `  note = {Exported from Pagewise (id: ${book.id})}`,
  ].filter(Boolean).join(',\n')
  return `@${type}{${key},\n${fields}\n}\n`
}

export function formatCslJson(book: BookMeta): string {
  const yr = yearOf(book)
  const csl = {
    id: citeKeyOf(book),
    type: book.kind === 'paper' ? 'article-journal' : 'book',
    title: book.title,
    author: book.author
      ? book.author.split(/[,;、，]/).map(s => s.trim()).filter(Boolean).map(literal => ({ literal }))
      : [],
    publisher: book.publisher || undefined,
    language: book.language || undefined,
    issued: yr ? { 'date-parts': [[Number(yr)]] } : undefined,
  }
  return JSON.stringify([csl], null, 2) + '\n'
}

function escapeTsvCell(val: string): string {
  return val.replace(/\t/g, ' ').replace(/\r?\n/g, '<br>')
}

export function formatAnkiTsv(book: BookMeta, annotations: AnnotationRec[]): string {
  const tag = `pagewise::${safeSlug(book.title).replace(/\s+/g, '_')}`
  const rows = annotations
    .filter(a => (a.text || '').trim() || (a.note || '').trim())
    .map(a => {
      const front = escapeTsvCell(a.text?.trim() || a.note?.trim() || '')
      const back = escapeTsvCell(
        [a.note?.trim() ? a.note.trim() : '', `— 《${book.title}》${book.author ? ` · ${book.author}` : ''}`]
          .filter(Boolean)
          .join('\n'),
      )
      return `${front}\t${back}\t${tag}`
    })
  return rows.join('\n') + (rows.length ? '\n' : '')
}

export function buildPagewiseDeepLink(bookId: string, locator?: string): string {
  const base = `pagewise://read/${encodeURIComponent(bookId)}`
  return locator?.trim() ? `${base}?loc=${encodeURIComponent(locator.trim())}` : base
}

export interface InkStrokeForSvg {
  width?: number
  points: Array<{ x: number; y: number }>
}

export interface ObsidianInkEntry {
  label?: string
  locator?: string
  strokes: InkStrokeForSvg[]
}

export interface ObsidianArtifactEntry {
  id?: string
  kind?: string
  title?: string
  bodyMarkdown?: string
  updatedAt?: number
}

function escapeXml(value: string): string {
  return value.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;')
}

export function formatInkStrokesSvg(
  strokes: readonly InkStrokeForSvg[],
  width = 800,
  height = 600,
): string {
  const w = Math.max(100, Math.round(width))
  const h = Math.max(100, Math.round(height))
  const valid = strokes.filter(s => Array.isArray(s.points) && s.points.length >= 2)
  const isNormalized = valid.length > 0 && valid.every(s => s.points.every(p => p.x >= 0 && p.x <= 1.05 && p.y >= 0 && p.y <= 1.05))
  const paths = valid.map(stroke => {
    const sw = Math.max(1, Math.min(12, stroke.width ?? 2.5))
    const d = stroke.points
      .map((pt, idx) => {
        const x = isNormalized ? pt.x * w : pt.x
        const y = isNormalized ? pt.y * h : pt.y
        return `${idx === 0 ? 'M' : 'L'}${x.toFixed(1)},${y.toFixed(1)}`
      })
      .join(' ')
    return `  <path d="${escapeXml(d)}" stroke="#000000" stroke-width="${sw.toFixed(1)}" stroke-linecap="round" stroke-linejoin="round" fill="none" />`
  })
  return [
    `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${w} ${h}" width="${w}" height="${h}">`,
    `  <rect width="${w}" height="${h}" fill="#FFFFFF" />`,
    ...paths,
    '</svg>',
  ].join('\n')
}

export function formatObsidianKnowledgeBundle(
  book: BookMeta,
  annotations: readonly AnnotationRec[],
  artifacts: readonly ObsidianArtifactEntry[] = [],
  inkEntries: readonly ObsidianInkEntry[] = [],
): string {
  const bookUri = buildPagewiseDeepLink(book.id)
  const yaml = [
    '---',
    `title: ${JSON.stringify(book.title)}`,
    `author: ${JSON.stringify(book.author || '')}`,
    book.publisher ? `publisher: ${JSON.stringify(book.publisher)}` : null,
    book.publicationDate ? `date: ${JSON.stringify(book.publicationDate)}` : null,
    `format: ${book.format}`,
    'source: pagewise',
    `book_id: ${book.id}`,
    `pagewise_uri: ${JSON.stringify(bookUri)}`,
    `annotation_count: ${annotations.length}`,
    `artifact_count: ${artifacts.length}`,
    `ink_sketch_count: ${inkEntries.length}`,
    book.tags?.length ? `tags: [${book.tags.map(t => JSON.stringify(t)).join(', ')}]` : null,
    '---',
  ].filter(Boolean).join('\n')

  const header = `# ${book.title}\n\n[在 Pagewise 中打开本书](${bookUri})`

  const notesSection = annotations.length
    ? [
        '## 划线与批注',
        annotations
          .map(a => {
            const kindLabel = a.kind === 'bookmark' ? 'bookmark' : 'quote'
            const quoteLines = (a.text || '').trim().split('\n').map(l => `> ${l}`).join('\n')
            const noteLine = a.note?.trim() ? `\n\n> [!note] 批注\n> ${a.note.trim().replace(/\n/g, '\n> ')}` : ''
            const deepLink = buildPagewiseDeepLink(book.id, a.cfi)
            const link = `\n\n[在 Pagewise 中跳转](${deepLink})${a.cfi ? ` · \`${a.cfi}\`` : ''}`
            return `> [!${kindLabel}] ${new Date(a.createdAt).toLocaleDateString()}\n${quoteLines}${noteLine}${link}`
          })
          .join('\n\n---\n\n'),
      ].join('\n\n')
    : ''

  const artifactSection = artifacts.length
    ? [
        '## AI 知识卡片与综述',
        artifacts
          .map(art => {
            const title = art.title?.trim() || art.kind || 'AI 卡片'
            const body = (art.bodyMarkdown || '').trim()
            return `### ${title}\n\n${body}`
          })
          .join('\n\n---\n\n'),
      ].join('\n\n')
    : ''

  const inkSection = inkEntries.length
    ? [
        '## 手写墨迹速写（SVG）',
        inkEntries
          .map((entry, idx) => {
            const label = entry.label?.trim() || `手写墨迹 #${idx + 1}`
            const deepLink = entry.locator ? `\n\n[跳转至墨迹位置](${buildPagewiseDeepLink(book.id, entry.locator)})` : ''
            const svg = formatInkStrokesSvg(entry.strokes)
            return `### ${label}${deepLink}\n\n${svg}`
          })
          .join('\n\n'),
      ].join('\n\n')
    : ''

  return [yaml, header, notesSection, artifactSection, inkSection].filter(Boolean).join('\n\n') + '\n'
}

export async function exportObsidianNote(book: BookMeta, annotations: AnnotationRec[]): Promise<ArchiveSaveResult> {
  return exportTextToDevice(`${safeSlug(book.title)}-obsidian.md`, formatObsidianMarkdown(book, annotations), 'text/markdown;charset=utf-8')
}

export async function exportObsidianKnowledgeBundle(
  book: BookMeta,
  annotations: readonly AnnotationRec[],
  artifacts: readonly ObsidianArtifactEntry[] = [],
  inkEntries: readonly ObsidianInkEntry[] = [],
): Promise<ArchiveSaveResult> {
  return exportTextToDevice(
    `${safeSlug(book.title)}-obsidian-bundle.md`,
    formatObsidianKnowledgeBundle(book, annotations, artifacts, inkEntries),
    'text/markdown;charset=utf-8',
  )
}

export async function exportBibTeXFile(book: BookMeta): Promise<ArchiveSaveResult> {
  return exportTextToDevice(`${safeSlug(book.title)}.bib`, formatBibTeX(book), 'application/x-bibtex;charset=utf-8')
}

export async function exportCslJsonFile(book: BookMeta): Promise<ArchiveSaveResult> {
  return exportTextToDevice(`${safeSlug(book.title)}.csl.json`, formatCslJson(book), 'application/json;charset=utf-8')
}

export async function exportAnkiDeck(book: BookMeta, annotations: AnnotationRec[]): Promise<ArchiveSaveResult> {
  return exportTextToDevice(`${safeSlug(book.title)}-anki.tsv`, formatAnkiTsv(book, annotations), 'text/tab-separated-values;charset=utf-8')
}

export async function exportAnnotatedPdfFile(
  book: BookMeta,
  client: PdfRasterClient,
  annotations: Array<{ page: number; rects: Array<{ x: number; y: number; w: number; h: number }>; color?: string; note?: string }>,
  inkEntries: Array<{ page: number; strokes: Array<{ width: number; points: Array<{ x: number; y: number }> }> }>,
): Promise<ArchiveSaveResult> {
  const bytes = await client.exportAnnotatedPdf(annotations, inkEntries)
  return exportBytesToDevice(`${safeSlug(book.title)}-annotated.pdf`, bytes, 'application/pdf')
}
