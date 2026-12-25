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

export async function exportObsidianNote(book: BookMeta, annotations: AnnotationRec[]): Promise<ArchiveSaveResult> {
  return exportTextToDevice(`${safeSlug(book.title)}-obsidian.md`, formatObsidianMarkdown(book, annotations), 'text/markdown;charset=utf-8')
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
