/**
 * LightRead 藏书交换包。
 *
 * 当前导出是符合 OKF v0.1 的开放知识包；导入仍兼容早期 JSON v1/v2 备份。
 * 开放 Profile 见 docs/library-okf-profile.md。
 */
import { strToU8, strFromU8, Zip, ZipPassThrough } from 'fflate'
import { readBoundedArchive, checkArchiveAbort, ARCHIVE_LIMITS, StoredArchiveBudget } from './boundedArchive'
import { parseDocument, stringify } from 'yaml'
import {
  getStorage,
  newId,
  type AnnotationRec,
  type BooklistWantedRec,
  type BookFormat,
  type BookMeta,
  type CatalogSourceRec,
} from '../storage'
import { importReadingLogRows, listReadingLog, normalizeRow, rowKey, type ReadingLogRow } from './readingLog.ts'
import { normalizeReadingStatus } from './readingStatus.ts'

import { parseClassification, classificationTags } from './bookClassification'
import { exportAllInkStrokes, importAllInkStrokes, type OnyxInkBackupEntry } from './onyxScribble.ts'

const LEGACY_JSON_FORMAT = 'org.lightread.library'
/** 每日阅读记录, 放在包根目录 (OKF 解析只看 .md, 不受影响); 旧包没有此文件 */
const READING_LOG_PATH = 'reading-log.json'
const READING_LOG_FORMAT = 'org.lightread.reading-log'
const LEGACY_JSON_VERSION = 2
/** 书单 (含待找条目), 放在包根目录; 旧包没有此文件. 见 docs/booklists.md */
const BOOKLISTS_PATH = 'booklists.json'
const BOOKLISTS_FORMAT = 'org.lightread.booklists'
const INK_STROKES_PATH = 'ink-strokes.json'
const INK_STROKES_FORMAT = 'org.pagewise.ink-strokes'
export const LIBRARY_ARCHIVE_EXTENSION = '.okf.zip'
export const OKF_VERSION = '0.1'

/**
 * Strips credentials before any settings snapshot is exported into a portable backup archive.
 */
export function stripSensitiveSettingsForBackup<T>(raw: T): T {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return raw
  const copy = structuredClone(raw) as Record<string, unknown>
  if ('aiApiKey' in copy) copy.aiApiKey = ''
  if ('httpProxy' in copy) copy.httpProxy = ''
  if (copy.aiProfiles && typeof copy.aiProfiles === 'object' && !Array.isArray(copy.aiProfiles)) {
    const profiles = copy.aiProfiles as Record<string, unknown>
    for (const [id, value] of Object.entries(profiles)) {
      if (value && typeof value === 'object' && !Array.isArray(value)) {
        const profile = { ...(value as Record<string, unknown>) }
        if ('apiKey' in profile) profile.apiKey = ''
        profiles[id] = profile
      }
    }
  }
  return copy as T
}
export const LIBRARY_OKF_PROFILE =
  'https://github.com/yzfly/LightRead/blob/main/docs/library-okf-profile.md#profile-version-10'

interface AssetDescriptor {
  path: string
  mediaType: string
  byteLength: number
  sha256: string
}

/** Optional producer cache beside the authoritative OKF index.md. */
interface CompatibilityManifest {
  format: typeof LEGACY_JSON_FORMAT
  version: 2 | 3
  exportedAt: string
  generator: { name: 'LightRead'; version: string }
  books: Array<BookMeta & {
    content: AssetDescriptor
    cover?: AssetDescriptor
  }>
  annotations: AnnotationRec[]
  sources: Array<Omit<CatalogSourceRec, 'username' | 'password'>>
}

interface RestorableAsset {
  path: string
  mediaType?: string
  byteLength?: number
  sha256?: string
}

interface RestorableBook {
  meta: BookMeta
  content: RestorableAsset
  cover?: RestorableAsset
}

interface RestorableManifest {
  version: 1 | 2 | 3 | 'okf-0.1'
  books: RestorableBook[]
  annotations: AnnotationRec[]
  sources: CatalogSourceRec[]
}

const BOOK_FORMATS = new Set<BookFormat>([
  'epub', 'mobi', 'azw3', 'azw', 'fb2', 'fbz',
  'cbz', 'cbr', 'djvu', 'pdf', 'txt', 'html', 'md',
])

const MEDIA_TYPES: Record<BookFormat, string> = {
  epub: 'application/epub+zip',
  mobi: 'application/x-mobipocket-ebook',
  azw3: 'application/vnd.amazon.mobi8-ebook',
  azw: 'application/vnd.amazon.ebook',
  fb2: 'application/x-fictionbook+xml',
  fbz: 'application/x-fictionbook+zip',
  cbz: 'application/vnd.comicbook+zip',
  cbr: 'application/vnd.comicbook-rar',
  djvu: 'image/vnd.djvu',
  pdf: 'application/pdf',
  txt: 'text/plain',
  html: 'text/html',
  md: 'text/markdown',
}

function contentSuffix(format: BookFormat): string {
  return format === 'fbz' ? '.fb2.zip' : `.${format}`
}

async function sha256(bytes: Uint8Array): Promise<string> {
  const digest = await crypto.subtle.digest('SHA-256', new Uint8Array(bytes))
  return [...new Uint8Array(digest)]
    .map(byte => byte.toString(16).padStart(2, '0'))
    .join('')
}

async function describeAsset(
  path: string,
  mediaType: string,
  bytes: Uint8Array,
): Promise<AssetDescriptor> {
  return {
    path,
    mediaType,
    byteLength: bytes.byteLength,
    sha256: await sha256(bytes),
  }
}

function archiveError(message: string): never {
  throw new Error(`藏书包无效: ${message}`)
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function optionalString(value: unknown): string | undefined {
  return typeof value === 'string' && value ? value : undefined
}

function optionalNumber(value: unknown): number | undefined {
  return typeof value === 'number' && Number.isFinite(value) ? value : undefined
}

function optionalRecord(value: unknown): Record<string, unknown> | undefined {
  return isRecord(value) ? value : undefined
}

function stringList(value: unknown): string[] {
  if (Array.isArray(value)) return value.filter(item => typeof item === 'string')
  return typeof value === 'string' && value ? [value] : []
}

function toIso(value?: number): string | undefined {
  return value === undefined ? undefined : new Date(value).toISOString()
}

function toTimestamp(value: unknown, fallback: number): number {
  if (typeof value === 'number' && Number.isFinite(value)) return value
  if (typeof value === 'string') {
    const parsed = Date.parse(value)
    if (Number.isFinite(parsed)) return parsed
  }
  return fallback
}

function compactRecord(value: Record<string, unknown>): Record<string, unknown> {
  return Object.fromEntries(Object.entries(value).filter(([, item]) => item !== undefined))
}

function okfDocument(frontmatter: Record<string, unknown>, body: string): Uint8Array {
  const yaml = stringify(compactRecord(frontmatter), { lineWidth: 0 }).trimEnd()
  return strToU8(`---\n${yaml}\n---\n\n${body.trim()}\n`)
}

function readOkfDocument(
  bytes: Uint8Array,
  path: string,
  frontmatterOptional = false,
): { frontmatter: Record<string, unknown>; body: string } {
  if (bytes.length > ARCHIVE_LIMITS.metadataBytes) archiveError(`${path} exceeds the 4 MiB metadata limit`)
  const text = strFromU8(bytes).replace(/\r\n/g, '\n')
  if (!text.startsWith('---\n')) {
    if (frontmatterOptional) return { frontmatter: {}, body: text }
    archiveError(`${path} 缺少 YAML frontmatter`)
  }
  const end = text.indexOf('\n---\n', 4)
  if (end < 0) archiveError(`${path} 的 YAML frontmatter 未闭合`)
  const document = parseDocument(text.slice(4, end), { prettyErrors: false })
  if (document.errors.length) archiveError(`${path} 的 YAML frontmatter 无法解析`)
  const frontmatter = document.toJS({ maxAliasCount: 20 }) as unknown
  if (!isRecord(frontmatter)) archiveError(`${path} 的 YAML frontmatter 必须是对象`)
  return { frontmatter, body: text.slice(end + 5) }
}

function normalizeBundlePath(value: string): string {
  const clean = value.split(/[?#]/, 1)[0].replace(/^\/+/, '')
  if (/^[a-z][a-z0-9+.-]*:/i.test(clean)) archiveError(`不支持外部资源 ${value}`)
  const parts: string[] = []
  for (const part of clean.split('/')) {
    if (!part || part === '.') continue
    if (part === '..') {
      if (!parts.length) archiveError(`资源路径越界 ${value}`)
      parts.pop()
    } else {
      parts.push(part)
    }
  }
  if (!parts.length) archiveError(`资源路径无效 ${value}`)
  return parts.join('/')
}

function resolveConceptResource(conceptPath: string, value: string): string {
  if (/^[a-z][a-z0-9+.-]*:/i.test(value)) archiveError(`不支持外部资源 ${value}`)
  if (value.startsWith('/')) return normalizeBundlePath(value)
  const directory = conceptPath.includes('/')
    ? conceptPath.slice(0, conceptPath.lastIndexOf('/') + 1)
    : ''
  return normalizeBundlePath(directory + value)
}

function formatFromPath(path: string): BookFormat | undefined {
  const lower = path.toLowerCase()
  if (lower.endsWith('.fb2.zip')) return 'fbz'
  const extension = lower.split('.').pop()
  return extension && BOOK_FORMATS.has(extension as BookFormat)
    ? extension as BookFormat
    : undefined
}

function assetToOkf(
  asset: AssetDescriptor,
  name: string,
  format?: BookFormat,
): Record<string, unknown> {
  return compactRecord({
    path: asset.path,
    name,
    format,
    media_type: asset.mediaType,
    byte_length: asset.byteLength,
    sha256: asset.sha256,
  })
}

function parseOkfAsset(
  value: unknown,
  conceptPath: string,
  label: string,
  fallbackResource?: string,
): RestorableAsset {
  const record = optionalRecord(value)
  const declaredPath = optionalString(record?.path)
  const path = declaredPath
    ? normalizeBundlePath(declaredPath)
    : fallbackResource
      ? resolveConceptResource(conceptPath, fallbackResource)
      : archiveError(`${label}.path 缺失`)
  const byteLength = optionalNumber(record?.byte_length ?? record?.byteLength)
  const digest = optionalString(record?.sha256)?.toLowerCase()
  if (digest && !/^[0-9a-f]{64}$/.test(digest)) archiveError(`${label}.sha256 无效`)
  return {
    path,
    mediaType: optionalString(record?.media_type ?? record?.mediaType),
    byteLength,
    sha256: digest,
  }
}

function oneLine(value: string): string {
  return value.replace(/\s+/g, ' ').trim()
}

function markdownQuote(value: string): string {
  return value.split(/\r?\n/).map(line => `> ${line}`).join('\n')
}

function markdownLabel(value: string): string {
  return value.replace(/([\\[\]])/g, '\\$1')
}

function optionalReadingStatus(value: unknown) {
  if (value == null) return undefined
  const normalized = normalizeReadingStatus(value)
  if (normalized === undefined) archiveError('readingStatus 无效')
  return normalized
}

/** 只接受存储层明确支持的字段，避免把包中的任意键写入数据库。 */
function parseBookMeta(value: unknown, index: number): BookMeta {
  if (!isRecord(value)) archiveError(`books[${index}] 不是对象`)
  const requiredStrings = ['id', 'title', 'format', 'fileName'] as const
  for (const key of requiredStrings) {
    if (typeof value[key] !== 'string' || !value[key]) {
      archiveError(`books[${index}].${key} 缺失`)
    }
  }
  if (typeof value.author !== 'string') {
    archiveError(`books[${index}].author 缺失`)
  }
  if (!BOOK_FORMATS.has(value.format as BookFormat)) {
    archiveError(`books[${index}].format 不受支持`)
  }
  if (!Array.isArray(value.tags) || !value.tags.every(tag => typeof tag === 'string')) {
    archiveError(`books[${index}].tags 必须是字符串数组`)
  }
  if (typeof value.addedAt !== 'number' || !Number.isFinite(value.addedAt)) {
    archiveError(`books[${index}].addedAt 缺失`)
  }

  return {
    id: value.id as string,
    title: value.title as string,
    author: value.author as string,
    format: value.format as BookFormat,
    fileName: value.fileName as string,
    description: optionalString(value.description),
    language: optionalString(value.language),
    publisher: optionalString(value.publisher),
    publicationDate: optionalString(value.publicationDate),
    readingStatus: optionalReadingStatus(value.readingStatus),
    tags: value.classification === undefined ? [...value.tags] as string[] : classificationTags(parseClassification(value.classification)),
    classification: value.classification === undefined ? undefined : parseClassification(value.classification),
    addedAt: value.addedAt,
    lastReadAt: optionalNumber(value.lastReadAt),
    location: optionalString(value.location),
    progress: optionalNumber(value.progress),
    source: optionalString(value.source),
    hasCover: Boolean(value.hasCover),
    readingSeconds: optionalNumber(value.readingSeconds),
    pinnedAt: optionalNumber(value.pinnedAt),
    kind: value.kind === 'paper' ? 'paper' : 'book',
  }
}

function parseAsset(value: unknown, label: string, checksummed: boolean): RestorableAsset {
  if (!isRecord(value) || typeof value.path !== 'string' || !value.path) {
    archiveError(`${label}.path 缺失`)
  }
  if (checksummed) {
    if (typeof value.mediaType !== 'string' || !value.mediaType) {
      archiveError(`${label}.mediaType 缺失`)
    }
    if (typeof value.byteLength !== 'number' || value.byteLength < 0) {
      archiveError(`${label}.byteLength 无效`)
    }
    if (typeof value.sha256 !== 'string' || !/^[0-9a-f]{64}$/i.test(value.sha256)) {
      archiveError(`${label}.sha256 无效`)
    }
  }
  return {
    path: value.path,
    mediaType: optionalString(value.mediaType),
    byteLength: optionalNumber(value.byteLength),
    sha256: optionalString(value.sha256)?.toLowerCase(),
  }
}

function parseAnnotations(value: unknown): AnnotationRec[] {
  if (!Array.isArray(value)) archiveError('annotations 必须是数组')
  return value.map((item, index) => {
    if (!isRecord(item)
      || typeof item.id !== 'string'
      || typeof item.bookId !== 'string'
      || typeof item.cfi !== 'string'
      || typeof item.text !== 'string'
      || typeof item.color !== 'string'
      || typeof item.createdAt !== 'number') {
      archiveError(`annotations[${index}] 字段不完整`)
    }
    return {
      id: item.id,
      bookId: item.bookId,
      kind: item.kind === 'bookmark' ? 'bookmark' : 'highlight',
      cfi: item.cfi,
      text: item.text,
      note: optionalString(item.note),
      color: item.color,
      createdAt: item.createdAt,
    }
  })
}

function parseSources(value: unknown, allowCredentials: boolean): CatalogSourceRec[] {
  if (!Array.isArray(value)) archiveError('sources 必须是数组')
  return value.map((item, index) => {
    if (!isRecord(item)
      || typeof item.id !== 'string'
      || typeof item.title !== 'string'
      || typeof item.url !== 'string'
      || typeof item.addedAt !== 'number') {
      archiveError(`sources[${index}] 字段不完整`)
    }
    return {
      id: item.id,
      title: item.title,
      url: item.url,
      kind: item.kind === 'arxiv' ? 'arxiv' : 'opds',
      builtin: Boolean(item.builtin),
      addedAt: item.addedAt,
      // v1 可能含有凭据，为保持旧备份可恢复而继续接受；v2 永不生成它们。
      username: allowCredentials ? optionalString(item.username) : undefined,
      password: allowCredentials ? optionalString(item.password) : undefined,
    }
  })
}

function parseManifest(raw: Uint8Array): RestorableManifest {
  let value: unknown
  try {
    value = JSON.parse(strFromU8(raw))
  } catch {
    archiveError('manifest.json 不是有效 JSON')
  }
  if (!isRecord(value)) archiveError('manifest.json 顶层必须是对象')

  if (value.format === LEGACY_JSON_FORMAT) {
    if (value.version !== LEGACY_JSON_VERSION && value.version !== 3) {
      archiveError(`不支持的格式版本 ${String(value.version)}`)
    }
    if (!Array.isArray(value.books)) archiveError('books 必须是数组')
    const books = value.books.map((item, index) => {
      const meta = parseBookMeta(item, index)
      const record = item as Record<string, unknown>
      return {
        meta,
        content: parseAsset(record.content, `books[${index}].content`, true),
        cover: record.cover == null
          ? undefined
          : parseAsset(record.cover, `books[${index}].cover`, true),
      }
    })
    return {
      version: value.version,
      books,
      annotations: parseAnnotations(value.annotations),
      sources: parseSources(value.sources, false),
    }
  }

  if (value.app === 'lightread' && value.version === 1) {
    if (!Array.isArray(value.books)) archiveError('books 必须是数组')
    const books = value.books.map((item, index) => {
      const meta = parseBookMeta(item, index)
      const record = item as Record<string, unknown>
      if (typeof record.fileEntry !== 'string' || !record.fileEntry) {
        archiveError(`books[${index}].fileEntry 缺失`)
      }
      return {
        meta,
        content: { path: record.fileEntry as string },
        cover: typeof record.coverEntry === 'string'
          ? { path: record.coverEntry, mediaType: 'image/jpeg' }
          : undefined,
      }
    })
    return {
      version: 1,
      books,
      annotations: parseAnnotations(value.annotations),
      sources: parseSources(value.sources, true),
    }
  }

  archiveError('不是 LightRead 藏书包')
}

/**
 * 导入开放 OKF bundle。LightRead Profile 字段可完整恢复；其他生产者只要提供
 * Book/Publication concept 和本地 file/resource，也能以通用元数据导入。
 */
function parseOkfBundle(entries: Record<string, Uint8Array>): RestorableManifest {
  const rootIndex = entries['index.md']
  if (rootIndex) {
    const { frontmatter } = readOkfDocument(rootIndex, 'index.md', true)
    const declared = optionalString(frontmatter.okf_version)
    if (declared && declared !== OKF_VERSION) {
      archiveError(`暂不支持 OKF ${declared}`)
    }
  }

  const books: RestorableBook[] = []
  const annotations: AnnotationRec[] = []
  const sources: CatalogSourceRec[] = []
  const conceptEntries = Object.entries(entries)
    .filter(([path]) => path.endsWith('.md'))
    .filter(([path]) => !['index.md', 'log.md'].includes(path.split('/').pop() ?? ''))

  // Markdown payloads may themselves contain arbitrary/invalid YAML. Defer each
  // candidate's parse failure until bounded concept documents establish asset roles;
  // every unreferenced metadata candidate still fails on its original parse error.
  const documents = conceptEntries.map(([conceptPath, bytes]) => {
    try { return { conceptPath, document: readOkfDocument(bytes, conceptPath) } }
    catch (error) { return { conceptPath, error } }
  })
  const referencedAssets = new Set<string>()
  const referenceErrors = new Map<string, unknown>()
  // The producer's concept documents precede its assets/ payloads for role discovery,
  // irrespective of ZIP entry order or YAML-like text inside a Markdown book.
  const discoveryOrder = [...documents].sort((a, b) => Number(a.conceptPath.startsWith('assets/')) - Number(b.conceptPath.startsWith('assets/')))
  for (const { conceptPath, document } of discoveryOrder) {
    if (!document || referencedAssets.has(conceptPath)) continue
    const { frontmatter } = document
    const file = optionalRecord(frontmatter.file)
    const resource = optionalString(frontmatter.resource)
    const type = optionalString(frontmatter.type)?.toLowerCase() ?? ''
    const looksLikeBook = frontmatter.entity === 'book' || Boolean(file)
      || ['book', 'publication', 'paper', 'article'].some(name => type.includes(name))
    if (!looksLikeBook || (!file && !resource)) continue
    try {
      referencedAssets.add(parseOkfAsset(file, conceptPath, `${conceptPath}.file`, resource).path)
      if (frontmatter.cover != null) referencedAssets.add(parseOkfAsset(frontmatter.cover, conceptPath, `${conceptPath}.cover`).path)
    } catch (error) { referenceErrors.set(conceptPath, error) }
  }

  for (const candidate of documents) {
    const { conceptPath } = candidate
    if (referencedAssets.has(conceptPath)) continue
    if (!candidate.document) throw candidate.error
    if (referenceErrors.has(conceptPath)) throw referenceErrors.get(conceptPath)
    const { frontmatter } = candidate.document
    const type = optionalString(frontmatter.type)
    if (!type) archiveError(`${conceptPath} 缺少 OKF 必需字段 type`)
    const entity = optionalString(frontmatter.entity)?.toLowerCase()
    const typeLower = type.toLowerCase()

    if (entity === 'catalog' || typeLower.includes('catalog')) {
      const resource = optionalString(frontmatter.url ?? frontmatter.resource)
      if (!resource) continue
      sources.push({
        id: optionalString(frontmatter.id) ?? conceptPath,
        title: optionalString(frontmatter.title) ?? resource,
        url: resource,
        kind: frontmatter.catalog_kind === 'arxiv' ? 'arxiv' : 'opds',
        builtin: false,
        addedAt: toTimestamp(frontmatter.added_at ?? frontmatter.timestamp, Date.now()),
      })
      continue
    }

    const fileRecord = optionalRecord(frontmatter.file)
    const looksLikeBook = entity === 'book'
      || ['book', 'publication', 'paper', 'article'].some(name => typeLower.includes(name))
      || Boolean(fileRecord)
    if (!looksLikeBook) continue

    const resource = optionalString(frontmatter.resource)
    const content = parseOkfAsset(fileRecord, conceptPath, `${conceptPath}.file`, resource)
    const declaredFormat = optionalString(fileRecord?.format)
    const format = declaredFormat && BOOK_FORMATS.has(declaredFormat as BookFormat)
      ? declaredFormat as BookFormat
      : formatFromPath(content.path)
    if (!format) archiveError(`${conceptPath} 的书籍格式不受支持`)
    const fileName = optionalString(fileRecord?.name)
      ?? content.path.split('/').pop()
      ?? `book.${format}`
    const title = optionalString(frontmatter.title)
      ?? fileName.replace(/\.[^.]+$/, '')
    const authors = stringList(frontmatter.authors ?? frontmatter.author)
    const reading = optionalRecord(frontmatter.reading_state) ?? {}
    const addedAt = toTimestamp(
      reading.added_at ?? frontmatter.timestamp,
      Date.now(),
    )
    const id = optionalString(frontmatter.id) ?? conceptPath
    const cover = frontmatter.cover == null
      ? undefined
      : parseOkfAsset(frontmatter.cover, conceptPath, `${conceptPath}.cover`)
    const collection = optionalString(frontmatter.collection)

    books.push({
      meta: {
        id,
        title,
        author: authors.join(', '),
        format,
        fileName,
        description: optionalString(frontmatter.description),
        language: optionalString(frontmatter.language),
        publisher: optionalString(frontmatter.publisher),
        publicationDate: optionalString(frontmatter.publication_date),
        readingStatus: optionalReadingStatus(reading.status),
        tags: frontmatter.classification === undefined ? stringList(frontmatter.tags) : classificationTags(parseClassification(frontmatter.classification)),
        classification: frontmatter.classification === undefined ? undefined : parseClassification(frontmatter.classification),
        addedAt,
        lastReadAt: reading.last_read_at == null
          ? undefined
          : toTimestamp(reading.last_read_at, addedAt),
        location: optionalString(reading.location),
        progress: optionalNumber(reading.progress),
        source: optionalString(frontmatter.provenance),
        hasCover: Boolean(cover),
        readingSeconds: optionalNumber(reading.reading_seconds),
        pinnedAt: reading.pinned_at == null
          ? undefined
          : toTimestamp(reading.pinned_at, addedAt),
        kind: collection === 'papers' || typeLower.includes('paper') ? 'paper' : 'book',
      },
      content: {
        ...content,
        mediaType: content.mediaType ?? MEDIA_TYPES[format],
      },
      cover,
    })

    const conceptAnnotations = Array.isArray(frontmatter.annotations)
      ? frontmatter.annotations
      : []
    for (const [annotationIndex, value] of conceptAnnotations.entries()) {
      if (!isRecord(value)) continue
      annotations.push({
        id: optionalString(value.id) ?? `${id}:annotation:${annotationIndex}`,
        bookId: id,
        kind: value.type === 'bookmark' ? 'bookmark' : 'highlight',
        cfi: optionalString(value.location ?? value.cfi) ?? '',
        text: optionalString(value.text) ?? '',
        note: optionalString(value.note),
        color: optionalString(value.color) ?? 'yellow',
        createdAt: toTimestamp(value.created_at, addedAt),
      })
    }
  }

  return { version: 'okf-0.1', books, annotations, sources }
}

async function verifyAsset(
  entries: Record<string, Uint8Array>,
  asset: RestorableAsset,
  label: string,
): Promise<Uint8Array> {
  const bytes = entries[asset.path]
  if (!bytes) archiveError(`${label} 缺少文件 ${asset.path}`)
  if (asset.byteLength !== undefined && bytes.byteLength !== asset.byteLength) {
    archiveError(`${label} 长度不匹配`)
  }
  if (asset.sha256 && await sha256(bytes) !== asset.sha256) {
    archiveError(`${label} SHA-256 校验失败`)
  }
  return bytes
}

function annotationKey(annotation: Omit<AnnotationRec, 'id' | 'bookId'>): string {
  return JSON.stringify([
    annotation.kind ?? 'highlight', annotation.cfi, annotation.text,
    annotation.note ?? '', annotation.color, annotation.createdAt,
  ])
}

/** 调用方负责把 zip 输出块写入磁盘或 Blob; 实现不应保留所有块。 */
export type ArchiveChunkSink = (chunk: Uint8Array) => void | Promise<void>

/**
 * 流式构建藏书包: 逐本读取源文件并立即写入 zip 输出, 不在 JS 中同时保存全部书字节
 * 与完整 zip。单本书的字节仍是瞬时内存上限 (源文件读取本身受 64 MB 限制)。
 */
export async function exportBackupToSink(write: ArchiveChunkSink, onProgress?: (msg: string) => void): Promise<void> {
  const storage = await getStorage()
  const books = await storage.listBooks()
  const bookIndex: string[] = []
  const exportedAt = new Date().toISOString()
  const pending: Uint8Array[] = []
  let pendingBytes = 0
  let finalChunkSeen = false
  let zipFailure: Error | null = null
  let emittedBytes = 0
  const budget = new StoredArchiveBudget()
  const zip = new Zip((error, chunk, final) => {
    if (error) { zipFailure = error; return }
    emittedBytes += chunk.byteLength
    if (emittedBytes > ARCHIVE_LIMITS.archiveBytes) {
      zipFailure = new Error('Archive output exceeds restore capacity. Split the library into smaller archives.')
      return
    }
    pending.push(chunk)
    pendingBytes += chunk.byteLength
    if (final) finalChunkSeen = true
  })
  const flush = async () => {
    if (zipFailure) throw zipFailure
    if (!pendingBytes) return
    const merged = new Uint8Array(pendingBytes)
    let offset = 0
    for (const chunk of pending) {
      merged.set(chunk, offset)
      offset += chunk.byteLength
    }
    pending.length = 0
    pendingBytes = 0
    await write(merged)
  }
  // store 模式: 书籍文件通常已压缩; 超过 4 MB 的输出立即交给 sink, 避免整包驻留。
  const addEntry = async (path: string, data: Uint8Array, role: 'metadata' | 'asset' = 'metadata') => {
    budget.add(path, data.length, role)
    const entry = new ZipPassThrough(path)
    zip.add(entry)
    entry.push(data, true)
    if (pendingBytes >= 4 * 1024 * 1024) await flush()
  }
  try {
  const compatibilityManifest: CompatibilityManifest = {
    format: LEGACY_JSON_FORMAT,
    version: books.some(book => book.classification !== undefined) ? 3 : LEGACY_JSON_VERSION,
    exportedAt,
    generator: { name: 'LightRead', version: __APP_VERSION__ },
    books: [],
    annotations: [],
    sources: [],
  }

  for (const [index, book] of books.entries()) {
    onProgress?.(`打包 ${book.title} (${index + 1}/${books.length})`)
    const contentPath = `assets/books/${book.id}/content${contentSuffix(book.format)}`
    const file = await storage.getBookFile(book.id)
    const fileBytes = new Uint8Array(await file.arrayBuffer())
    await addEntry(contentPath, fileBytes, 'asset')
    const content = await describeAsset(contentPath, MEDIA_TYPES[book.format], fileBytes)

    let cover: AssetDescriptor | undefined
    const coverUrl = await storage.getCoverUrl(book.id)
    if (book.hasCover && !coverUrl) throw new Error('Cover file is missing')
    if (coverUrl) {
      try {
        const response = await fetch(coverUrl)
        if (!response.ok) throw new Error(`Cover read failed: ${response.status} ${response.statusText}`)
        const coverBlob = await response.blob()
        if (!coverBlob.size) throw new Error('Cover file is empty')
        const coverPath = `assets/books/${book.id}/cover.jpg`
        const coverBytes = new Uint8Array(await coverBlob.arrayBuffer())
        await addEntry(coverPath, coverBytes, 'asset')
        cover = await describeAsset(coverPath, coverBlob.type || 'image/jpeg', coverBytes)
      } finally {
        URL.revokeObjectURL(coverUrl)
      }
    }

    const annotations = await storage.listAnnotations(book.id)
    compatibilityManifest.books.push({
      ...book,
      hasCover: Boolean(cover),
      content,
      cover,
    })
    compatibilityManifest.annotations.push(...annotations)
    const timestamp = Math.max(book.addedAt, book.lastReadAt ?? 0, book.pinnedAt ?? 0)
    const frontmatter = compactRecord({
      type: book.kind === 'paper' ? 'Scholarly Paper' : 'Book',
      title: book.title,
      description: book.description ? oneLine(book.description) : undefined,
      resource: `../${contentPath}`,
      tags: book.tags,
      classification: book.classification === undefined ? undefined : parseClassification(book.classification),
      timestamp: toIso(timestamp),
      profile: LIBRARY_OKF_PROFILE,
      entity: 'book',
      id: book.id,
      authors: book.author ? [book.author] : [],
      language: book.language,
      publisher: book.publisher,
      publication_date: book.publicationDate,
      collection: book.kind === 'paper' ? 'papers' : 'books',
      provenance: book.source,
      file: assetToOkf(content, book.fileName, book.format),
      cover: cover ? assetToOkf(cover, 'cover.jpg') : undefined,
      reading_state: compactRecord({
        added_at: toIso(book.addedAt),
        last_read_at: toIso(book.lastReadAt),
        location: book.location,
        progress: book.progress,
        reading_seconds: book.readingSeconds,
        status: book.readingStatus,
        pinned_at: toIso(book.pinnedAt),
      }),
      annotations: annotations.map(annotation => compactRecord({
        id: annotation.id,
        type: annotation.kind ?? 'highlight',
        location: annotation.cfi,
        text: annotation.text,
        note: annotation.note,
        color: annotation.color,
        created_at: toIso(annotation.createdAt),
      })),
    })

    const body: string[] = [
      '# Bibliographic metadata',
      '',
      `- **Title:** ${book.title}`,
      `- **Authors:** ${book.author || 'Unknown'}`,
      `- **Language:** ${book.language || 'Unspecified'}`,
      `- **Format:** ${book.format.toUpperCase()}`,
      `- **Collection:** ${book.kind === 'paper' ? 'Papers' : 'Books'}`,
    ]
    if (book.description) body.push('', '# Description', '', book.description)
    body.push(
      '',
      '# Reading state',
      '',
      `- **Progress:** ${Math.round((book.progress ?? 0) * 100)}%`,
      `- **Reading time:** ${book.readingSeconds ?? 0} seconds`,
    )
    if (annotations.length) {
      body.push('', '# Annotations')
      for (const annotation of annotations) {
        body.push(
          '',
          `## ${annotation.kind === 'bookmark' ? 'Bookmark' : 'Highlight'} · ${toIso(annotation.createdAt)}`,
        )
        if (annotation.text) body.push('', markdownQuote(annotation.text))
        if (annotation.note) body.push('', annotation.note)
      }
    }
    body.push('', '# Resources', '', `- [Original file](../${contentPath})`)
    if (cover) body.push(`- [Cover](../${cover.path})`)

    const conceptPath = `books/${book.id}.md`
    await addEntry(conceptPath, okfDocument(frontmatter, body.join('\n')))
    const summary = oneLine(book.description ?? `${book.author || 'Unknown author'} · ${book.format.toUpperCase()}`)
    bookIndex.push(`* [${markdownLabel(book.title)}](${book.id}.md) - ${summary}`)
  }

  await addEntry('books/index.md', strToU8(`# Books\n\n${bookIndex.join('\n') || 'No books.'}\n`))

  const catalogIndex: string[] = []
  const sources = (await storage.listSources()).filter(source => !source.builtin)
  compatibilityManifest.sources = sources.map(source => {
    const { username: _username, password: _password, ...publicSource } = source
    return publicSource
  })
  for (const source of sources) {
    const conceptPath = `catalogs/${source.id}.md`
    const frontmatter = compactRecord({
      type: source.kind === 'arxiv' ? 'Scholarly Catalog' : 'OPDS Catalog',
      title: source.title,
      description: `An open ${source.kind === 'arxiv' ? 'scholarly' : 'publication'} catalog.`,
      resource: source.url,
      tags: ['catalog', source.kind],
      timestamp: toIso(source.addedAt),
      profile: LIBRARY_OKF_PROFILE,
      entity: 'catalog',
      id: source.id,
      catalog_kind: source.kind,
      url: source.url,
      added_at: toIso(source.addedAt),
    })
    await addEntry(conceptPath, okfDocument(frontmatter, [
      '# Catalog',
      '',
      `- **Name:** ${source.title}`,
      `- **Protocol:** ${source.kind === 'arxiv' ? 'arXiv API' : 'OPDS'}`,
      `- **URL:** ${source.url}`,
    ].join('\n')))
    catalogIndex.push(`* [${markdownLabel(source.title)}](${source.id}.md) - ${source.url}`)
  }
  if (catalogIndex.length) {
    await addEntry('catalogs/index.md', strToU8(`# Catalogs\n\n${catalogIndex.join('\n')}\n`))
  }

  onProgress?.('压缩中…')
  const rootSections = [
    '# Books',
    '',
    `* [Books](books/) - ${books.length} publication${books.length === 1 ? '' : 's'}`,
  ]
  if (sources.length) {
    rootSections.push('', '# Catalogs', '', `* [Catalogs](catalogs/) - ${sources.length} catalog${sources.length === 1 ? '' : 's'}`)
  }
  rootSections.push('', `Exported by LightRead ${__APP_VERSION__} at ${exportedAt}.`)
  await addEntry('index.md', okfDocument({ okf_version: OKF_VERSION }, rootSections.join('\n')))
  await addEntry('manifest.json', strToU8(JSON.stringify(compatibilityManifest, null, 2)))
  try {
    const rows = await listReadingLog()
    if (rows.length) {
      await addEntry(READING_LOG_PATH, strToU8(JSON.stringify({ format: READING_LOG_FORMAT, version: 1, rows })))
    }
  } catch (err) {
    zip.terminate()
    throw new Error(`Reading log export failed; archive is incomplete: ${err instanceof Error ? err.message : String(err)}`, { cause: err })
  }
  try {
    const lists = await storage.listBooklists()
    if (lists.length) {
      const wanted = await storage.listBooklistWanted()
      const exported = []
      for (const list of lists) {
        exported.push({
          id: list.id,
          name: list.name,
          createdAt: list.createdAt,
          items: await storage.listBooklistItems(list.id),
          wanted: wanted.filter(entry => entry.booklistId === list.id),
        })
      }
      await addEntry(BOOKLISTS_PATH, strToU8(JSON.stringify({ format: BOOKLISTS_FORMAT, version: 1, lists: exported })))
    }
  } catch (err) {
    zip.terminate()
    throw new Error(`Booklists export failed; archive is incomplete: ${err instanceof Error ? err.message : String(err)}`, { cause: err })
  }
  const inkEntries = await exportAllInkStrokes()
  if (inkEntries.length) {
    await addEntry(INK_STROKES_PATH, strToU8(JSON.stringify({ format: INK_STROKES_FORMAT, version: 1, entries: inkEntries })))
  }
  zip.end()
  if (zipFailure) throw zipFailure
  if (!finalChunkSeen) throw new Error('Archive compression did not finish')
  if (emittedBytes !== budget.zipBytes) throw new Error('ZIP layout differs from the restore capacity calculation; export was not completed')
  await flush()
  } finally {
    zip.terminate()
    pending.length = 0
  }
}

/** Browser/desktop compatibility: collect streamed chunks into a Blob. */
export async function exportBackup(onProgress?: (msg: string) => void): Promise<Blob> {
  const chunks: Uint8Array[] = []
  await exportBackupToSink(chunk => { chunks.push(chunk) }, onProgress)
  // SAFETY: every chunk is a Uint8Array created by this function; TS only sees the generic ArrayBufferLike view.
  return new Blob(chunks as unknown as BlobPart[], { type: 'application/zip' })
}

export interface RestoreProgress {
  books: number
  annotations: number
  sources: number
  booklists: number
  booklistItems: number
  wanted: number
  readingLog: number
}

/** Confirmed operations only; the failed storage call may itself have partially committed. */
export class ArchiveRestoreError extends Error {
  readonly progress: RestoreProgress
  readonly operation: string
  constructor(progress: RestoreProgress, operation: string, cause: unknown) {
    super(`Partial restore: ${JSON.stringify(progress)}; failed at ${operation}. The failed operation may have written data; no rollback was performed. ${cause instanceof Error ? cause.message : String(cause)}`, { cause })
    this.name = 'ArchiveRestoreError'
    this.progress = progress
    this.operation = operation
  }
}

export async function importBackup(
  file: File,
  onProgress?: (msg: string) => void,
  signal?: AbortSignal,
): Promise<RestoreProgress> {
  let manifest: RestorableManifest | undefined
  const entries = await readBoundedArchive(file, signal, metadata => {
    manifest = metadata['index.md']
      ? parseOkfBundle(metadata)
      : metadata['manifest.json']
        ? parseManifest(metadata['manifest.json'])
        : archiveError('缺少 OKF index.md 或旧版 manifest.json')
    return new Set(manifest.books.flatMap(book => [book.content.path, ...(book.cover ? [book.cover.path] : [])]))
  })
  if (!manifest) archiveError('缺少可恢复的藏书清单')

  // 在写入任何数据前验证所有载荷，防止损坏的包只恢复一半。
  onProgress?.('校验藏书包…')
  const payloads: Array<{ content: Uint8Array; cover?: Uint8Array }> = []
  for (const [index, book] of manifest.books.entries()) {
    const content = await verifyAsset(entries, book.content, `books[${index}].content`)
    const cover = book.cover
      ? await verifyAsset(entries, book.cover, `books[${index}].cover`)
      : undefined
    payloads.push({ content, cover })
  }

  const logRows = entries[READING_LOG_PATH] ? parseReadingLog(entries[READING_LOG_PATH]) : undefined
  const booklists = entries[BOOKLISTS_PATH] ? parseBooklists(entries[BOOKLISTS_PATH]) : undefined
  const inkEntries = entries[INK_STROKES_PATH] ? parseInkStrokes(entries[INK_STROKES_PATH]) : undefined
  const archiveIds = new Set<string>()
  for (const book of manifest.books) {
    if (archiveIds.has(book.meta.id)) archiveError(`duplicate book id: ${book.meta.id}`)
    archiveIds.add(book.meta.id)
  }
  const storage = await getStorage()
  const existing = await storage.listBooks()
  const existingByKey = new Map<string, string[]>()
  for (const book of existing) {
    const key = JSON.stringify([book.title, book.fileName, book.format])
    const ids = existingByKey.get(key) ?? []
    ids.push(book.id)
    existingByKey.set(key, ids)
  }
  const idMap = new Map<string, string>()
  const progress: RestoreProgress = { books: 0, annotations: 0, sources: 0, booklists: 0, booklistItems: 0, wanted: 0, readingLog: 0 }
  let operation = 'book content comparison'
  try {
  for (const [index, book] of manifest.books.entries()) {
    onProgress?.(`恢复 ${book.meta.title} (${index + 1}/${manifest.books.length})`)
    checkArchiveAbort(signal)
    operation = `compare content ${index + 1}`
    const payload = payloads[index]
    const key = JSON.stringify([book.meta.title, book.meta.fileName, book.meta.format])
    let duplicateId: string | undefined
    for (const candidate of existingByKey.get(key) ?? []) {
      const blob = await storage.getBookFile(candidate)
      if (!blob) throw new Error(`Cannot verify existing content: ${candidate}`)
      if (blob.size > ARCHIVE_LIMITS.entryBytes) throw new Error('Existing book exceeds 64 MiB comparison budget; restore a smaller archive separately')
      if (blob.size !== payload.content.length) continue
      // Compare bounded slices, not names, cached hashes, or metadata supplied by the archive.
      let equal = true
      for (let offset = 0; offset < blob.size; offset += 65536) {
        checkArchiveAbort(signal)
        const bytes = new Uint8Array(await blob.slice(offset, offset + 65536).arrayBuffer())
        if (bytes.some((byte, i) => byte !== payload.content[offset + i])) { equal = false; break }
      }
      if (equal) { duplicateId = candidate; break }
    }
    if (duplicateId) {
      idMap.set(book.meta.id, duplicateId)
      continue
    }
    const blob = new Blob([new Uint8Array(payload.content)], {
      type: book.content.mediaType || MEDIA_TYPES[book.meta.format],
    })
    const cover = payload.cover
      ? new Blob([new Uint8Array(payload.cover)], {
        type: book.cover?.mediaType || 'image/jpeg',
      })
      : undefined
    const { id: _oldId, hasCover: _hasCover, ...meta } = book.meta
    checkArchiveAbort(signal)
    operation = `add book ${index + 1}`
    const newId = await storage.addBook(meta, blob, cover)
    progress.books++
    idMap.set(book.meta.id, newId)
    const ids = existingByKey.get(key) ?? []
    ids.push(newId)
    existingByKey.set(key, ids)
  }

  // Only byte-verified matches may receive annotations from another archive book.
  const annotationKeys = new Map<string, Set<string>>()
  for (const annotation of manifest.annotations) {
    const newBookId = idMap.get(annotation.bookId)
    if (!newBookId) continue
    let known = annotationKeys.get(newBookId)
    if (!known) {
      operation = 'list existing annotations'
      known = new Set((await storage.listAnnotations(newBookId)).map(existingAnnotation =>
        annotationKey(existingAnnotation)))
      annotationKeys.set(newBookId, known)
    }
    const { id: _id, bookId: _bookId, ...rest } = annotation
    const key = annotationKey(rest)
    if (known.has(key)) continue
    checkArchiveAbort(signal)
    operation = 'add annotation'
    await storage.addAnnotation({ ...rest, bookId: newBookId })
    progress.annotations++
    known.add(key)
  }

  operation = 'list existing catalog sources'
  const existingSources = new Set((await storage.listSources()).map(source => source.url))
  for (const source of manifest.sources) {
    if (source.builtin || existingSources.has(source.url)) continue
    const { id: _id, ...rest } = source
    checkArchiveAbort(signal)
    operation = 'add catalog source'
    await storage.addSource({ ...rest, kind: rest.kind ?? 'opds' })
    progress.sources++
    existingSources.add(source.url)
  }

  if (booklists) {
    operation = 'restore booklists'
    await importBooklists(booklists, idMap, progress, signal)
  }
  if (logRows) {
    checkArchiveAbort(signal)
    operation = 'restore reading log'
    progress.readingLog = await importReadingLog(logRows, idMap)
  }
  if (inkEntries) {
    checkArchiveAbort(signal)
    operation = 'restore ink strokes'
    await importAllInkStrokes(inkEntries, idMap)
  }
  return progress
  } catch (cause) {
    throw new ArchiveRestoreError({ ...progress }, operation, cause)
  }
}

/**
 * 导入阅读记录: 本机记录 (`id:` 行) 的 bookId 换成恢复后的新 id, 再按 key 取较大值合并,
 * 重复导入幂等. 书不在包里 (导出前已删) 的行原样保留, 只显示书名快照.
 */
function parseOptionalJson(bytes: Uint8Array, path: string): Record<string, unknown> {
  let parsed: unknown
  try { parsed = JSON.parse(strFromU8(bytes)) }
  catch { archiveError(`${path} is not valid JSON`) }
  if (!isRecord(parsed)) archiveError(`${path} must be an object`)
  return parsed
}

function parseReadingLog(bytes: Uint8Array): ReadingLogRow[] {
  const parsed = parseOptionalJson(bytes, READING_LOG_PATH)
  if (!isRecord(parsed) || parsed.format !== READING_LOG_FORMAT || parsed.version !== 1 || !Array.isArray(parsed.rows)) {
    archiveError('reading-log.json format/version/rows invalid')
  }
  const keys = new Set<string>()
  return parsed.rows.map((raw, index) => {
    const row = normalizeRow(raw)
    if (!row || !isRecord(raw) || typeof raw.seconds !== 'number' || !Number.isFinite(raw.seconds)
      || (raw.updatedAt !== undefined && (typeof raw.updatedAt !== 'number' || !Number.isFinite(raw.updatedAt)))
      || (raw.title !== undefined && typeof raw.title !== 'string')
      || (raw.kind !== undefined && raw.kind !== 'book' && raw.kind !== 'paper')
      || (raw.device !== undefined && raw.device !== row.device)
      || (raw.day !== undefined && raw.day !== row.day)
      || (raw.bookId !== undefined && raw.bookId !== row.bookId)
      || (raw.hash !== undefined && raw.hash !== row.hash)
      || !Number.isFinite(Date.parse(`${row.day}T00:00:00Z`))
      || new Date(`${row.day}T00:00:00Z`).toISOString().slice(0, 10) !== row.day
      || keys.has(row.key)) archiveError(`reading-log.json row ${index} invalid or duplicate`)
    keys.add(row.key)
    return row
  })
}

async function importReadingLog(rows: ReadingLogRow[], idMap: Map<string, string>): Promise<number> {
  const byKey = new Map<string, ReadingLogRow>()
  for (const original of rows) {
    const row = { ...original }
    const newId = row.bookId ? idMap.get(row.bookId) : undefined
    if (newId) {
      row.bookId = newId
      row.key = rowKey(row.device, row.day, `id:${newId}`)
    }
    const prev = byKey.get(row.key)
    // 映射后撞到同一行 (两本旧书恢复成同一本): 秒数相加
    byKey.set(row.key, prev ? { ...prev, seconds: prev.seconds + row.seconds } : row)
  }
  return importReadingLogRows([...byKey.values()])
}

function parseInkStrokes(bytes: Uint8Array): OnyxInkBackupEntry[] {
  const parsed = parseOptionalJson(bytes, INK_STROKES_PATH)
  if (!isRecord(parsed) || parsed.format !== INK_STROKES_FORMAT || parsed.version !== 1 || !Array.isArray(parsed.entries)) {
    archiveError('ink-strokes.json format/version/entries invalid')
  }
  return parsed.entries.map((raw, index) => {
    if (
      !isRecord(raw)
      || typeof raw.bookId !== 'string'
      || !raw.bookId.trim()
      || typeof raw.pageKey !== 'string'
      || !raw.pageKey.trim()
      || !Array.isArray(raw.strokes)
      || !raw.strokes.every(stroke =>
        isRecord(stroke)
        && typeof stroke.id === 'string'
        && stroke.id.length > 0
        && (stroke.tool === 'fountain' || stroke.tool === 'pencil' || stroke.tool === 'marker')
        && typeof stroke.width === 'number'
        && Number.isFinite(stroke.width)
        && stroke.width > 0
        && typeof stroke.createdAt === 'number'
        && Number.isFinite(stroke.createdAt)
        && Array.isArray(stroke.points)
        && stroke.points.length > 0
        && stroke.points.every(pt =>
          isRecord(pt)
          && typeof pt.x === 'number'
          && Number.isFinite(pt.x)
          && typeof pt.y === 'number'
          && Number.isFinite(pt.y)
          && typeof pt.p === 'number'
          && Number.isFinite(pt.p),
        ),
      )
    ) {
      archiveError(`ink-strokes.json entry ${index} invalid`)
    }
    return raw as unknown as OnyxInkBackupEntry
  })
}

/**
 * 导入书单: 同 id 的书单已存在则并入, 否则同名书单并入, 否则按原 id 新建; 条目的书 id 换成恢复后的新 id
 * (包里没有的书跳过); 待找条目按 id 去重, 重复导入幂等.
 */
function parseBooklists(bytes: Uint8Array): Record<string, unknown>[] {
  const parsed = parseOptionalJson(bytes, BOOKLISTS_PATH)
  if (!isRecord(parsed) || parsed.format !== BOOKLISTS_FORMAT || parsed.version !== 1 || !Array.isArray(parsed.lists)) archiveError('booklists.json format/version/lists invalid')
  return parsed.lists.map((raw, index) => {
    if (!isRecord(raw) || !optionalString(raw.name)?.trim()
      || !Array.isArray(raw.items) || !raw.items.every(item => isRecord(item) && optionalString(item.bookId))
      || !Array.isArray(raw.wanted) || !raw.wanted.every(item => isRecord(item) && optionalString(item.title)?.trim())) archiveError(`booklists.json list ${index} invalid`)
    return raw
  })
}

async function importBooklists(lists: Record<string, unknown>[], idMap: Map<string, string>, progress: RestoreProgress, signal?: AbortSignal): Promise<void> {
  const storage = await getStorage()
  const existing = await storage.listBooklists()
  const wantedIds = new Set((await storage.listBooklistWanted()).map(entry => entry.id))
  for (const raw of lists) {
    checkArchiveAbort(signal)
    if (!isRecord(raw)) continue
    const name = optionalString(raw.name)?.trim()
    const sourceId = optionalString(raw.id)
    if (!name) continue
    const target = existing.find(list => list.id === sourceId)
      ?? existing.find(list => list.name.trim().toLocaleLowerCase() === name.toLocaleLowerCase())
    let listId = target?.id
    if (!listId) {
      listId = await storage.createBooklist(name, {
        id: sourceId,
        createdAt: optionalNumber(raw.createdAt),
      })
      existing.push({ id: listId, name, createdAt: optionalNumber(raw.createdAt) ?? Date.now(), updatedAt: Date.now() })
      progress.booklists++
    }
    const items = Array.isArray(raw.items) ? raw.items.filter(isRecord) : []
    for (const item of items) {
      const bookId = idMap.get(String(item.bookId ?? ''))
      if (bookId) {
        checkArchiveAbort(signal)
        await storage.addBooksToBooklist(listId, [bookId], { addedAt: optionalNumber(item.addedAt) })
        progress.booklistItems++
      }
    }
    const wanted: BooklistWantedRec[] = []
    for (const entry of Array.isArray(raw.wanted) ? raw.wanted.filter(isRecord) : []) {
      const title = optionalString(entry.title)?.trim()
      if (!title) continue
      const id = optionalString(entry.id) ?? newId()
      if (wantedIds.has(id)) continue
      wantedIds.add(id)
      const rec: BooklistWantedRec = {
        id,
        booklistId: listId,
        title,
        author: optionalString(entry.author) ?? '',
        addedAt: optionalNumber(entry.addedAt) ?? Date.now(),
      }
      const year = optionalNumber(entry.year)
      if (year !== undefined && Number.isInteger(year)) rec.year = year
      for (const key of ['isbn', 'note', 'originalTitle', 'originalAuthor'] as const) {
        const value = optionalString(entry[key])
        if (value) rec[key] = value
      }
      wanted.push(rec)
    }
    checkArchiveAbort(signal)
    await storage.putBooklistWanted(wanted)
    progress.wanted += wanted.length
  }
}
