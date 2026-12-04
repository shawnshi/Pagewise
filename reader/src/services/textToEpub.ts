/**
 * 文本类格式 (TXT / Markdown) 动态转换为内存中的 EPUB,
 * 复用 foliate-view 的分页、目录、进度、样式能力.
 */
import { zipSync, strToU8 } from 'fflate'
import { marked } from 'marked'
import { CHAPTER_RE } from './smartToc'
import { looksHardWrapped, packSections, toParagraphs } from './txtParagraphs'

/** TXT 常见 GBK 编码, 优先严格 UTF-8, 失败回退 GB18030 */
export async function decodeText(blob: Blob): Promise<string> {
  const buf = await blob.arrayBuffer()
  try {
    return new TextDecoder('utf-8', { fatal: true }).decode(buf)
  } catch (error) {
    if (!(error instanceof TypeError)) throw error
    return new TextDecoder('gb18030', { fatal: true }).decode(buf)
  }
}

const escapeXml = (s: string) =>
  s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;')

/** 任意 HTML 字符串 → 良构 XHTML body 内容 (EPUB 要求 XML 良构) */
function toWellFormedBody(html: string): { body: string; title?: string } {
  const doc = new DOMParser().parseFromString(html, 'text/html')
  const title = doc.querySelector('title')?.textContent
    ?? doc.querySelector('h1, h2')?.textContent
    ?? undefined
  // 移除脚本与外部引用, 保证离线与安全
  doc.querySelectorAll('script, link, iframe, object, embed').forEach(el => el.remove())
  const body = new XMLSerializer().serializeToString(doc.body)
    .replace(/^<body[^>]*>/, '')
    .replace(/<\/body>$/, '')
  return { body, title: title?.trim() }
}

interface Chapter {
  title: string
  html: string
}

/** TXT 按章节标题切分; 无标题命中时按段落数均匀切块, 避免单章过大 */
function splitTxtChapters(text: string, fallbackTitle: string): Chapter[] {
  const lines = text.split(/\r\n?|\n/)
  // 整本判定一次: 固定列宽硬换行的 TXT 合并段内断行
  const wrapped = looksHardWrapped(lines)
  const finishTxt = (c: { title: string; lines: string[] }) => finishTxtChapter(c, wrapped)
  const chapters: Chapter[] = []
  let current: { title: string; lines: string[] } | null = null
  let preface: string[] = []

  for (const line of lines) {
    if (CHAPTER_RE.test(line)) {
      if (current) chapters.push(finishTxt(current))
      else if (preface.some(l => l.trim())) chapters.push(finishTxt({ title: '开篇', lines: preface }))
      current = { title: line.trim(), lines: [] }
    } else if (current) {
      current.lines.push(line)
    } else {
      preface.push(line)
    }
  }
  if (current) chapters.push(finishTxt(current))

  if (chapters.length === 0) {
    // 无章节结构: 每 300 段切一块
    const paras = toParagraphs(lines, wrapped)
    const CHUNK = 300
    for (let i = 0; i < paras.length; i += CHUNK) {
      chapters.push(finishTxtChapter({
        title: chapters.length === 0 ? fallbackTitle : `${fallbackTitle} (${chapters.length + 1})`,
        lines: paras.slice(i, i + CHUNK),
      }, false))
    }
  }
  if (chapters.length === 0) chapters.push({ title: fallbackTitle, html: '<p>(空文件)</p>' })
  return chapters
}

function finishTxtChapter(c: { title: string; lines: string[] }, wrapped: boolean): Chapter {
  const paras = toParagraphs(c.lines, wrapped)
    .map(l => `<p>${escapeXml(l)}</p>`)
    .join('\n')
  return {
    title: c.title,
    html: `<h2>${escapeXml(c.title)}</h2>\n${paras}`,
  }
}

/** Markdown 按一级/二级标题切分章节 */
function splitMdChapters(md: string, fallbackTitle: string): Chapter[] {
  const html = marked.parse(md, { async: false }) as string
  const { body } = toWellFormedBody(html)
  // 借助 DOM 按 h1/h2 切分
  const doc = new DOMParser().parseFromString(`<div id="root">${body}</div>`, 'text/html')
  const root = doc.getElementById('root')!
  const chapters: Chapter[] = []
  let current: { title: string; nodes: string[] } | null = null
  const flush = () => {
    if (current && current.nodes.length)
      chapters.push({ title: current.title, html: current.nodes.join('\n') })
  }
  for (const node of Array.from(root.children)) {
    const isHeading = node.tagName === 'H1' || node.tagName === 'H2'
    if (isHeading) {
      flush()
      current = { title: node.textContent?.trim() || fallbackTitle, nodes: [] }
    }
    if (!current) current = { title: fallbackTitle, nodes: [] }
    current.nodes.push(new XMLSerializer().serializeToString(node))
  }
  flush()
  if (chapters.length === 0) chapters.push({ title: fallbackTitle, html: body || '<p>(空文件)</p>' })
  return chapters
}

const CSS = `
html { font-family: inherit; line-height: 1.8; }
/* 一个分节装多章: 翻页模式每章另起一页, 滚动模式章间留白 */
.chapter + .chapter { break-before: column; margin-top: 3em; }
p { margin: 0 0 0.8em; text-indent: 2em; }
h1, h2, h3 { line-height: 1.4; }
img { max-width: 100%; }
pre { white-space: pre-wrap; background: #f5f6f7; padding: 0.8em; border-radius: 6px; }
`

/** 内存 EPUB 的版式版本; 变化会让旧的阅读位置 CFI 失效 (阅读页据此改按进度比例恢复) */
export const TEXT_EPUB_LAYOUT = '2'

function chapterXhtml(title: string, body: string): string {
  return `<?xml version="1.0" encoding="utf-8"?>
<html xmlns="http://www.w3.org/1999/xhtml">
<head><title>${escapeXml(title)}</title><link rel="stylesheet" href="style.css"/></head>
<body>${body}</body>
</html>`
}

/** 将文本类文件封装为 EPUB Blob */
export async function convertToEpubLocal(
  blob: Blob,
  fileName: string,
  format: 'txt' | 'md',
): Promise<{ epub: Blob; title: string }> {
  if (format !== 'txt' && format !== 'md') throw new Error('Unsupported text format')
  const baseName = fileName.replace(/\.[^.]+$/, '')
  const text = await decodeText(blob)
  if (!text.trim()) throw new Error('Text file is empty')

  let chapters: Chapter[]
  let title = baseName
  if (format === 'txt') {
    chapters = splitTxtChapters(text, baseName)
  } else {
    chapters = splitMdChapters(text, baseName)
    if (chapters.length && chapters[0].title !== baseName) title = chapters[0].title
  }

  // 章 → 分节: 目录项指向分节内的章锚点 (foliate 按片段判定当前章节)
  const sections = packSections(chapters.map((c, i) => ({ ...c, id: `c${i}` })))
  const hrefOf = new Map<string, string>()
  sections.forEach((sec, j) => sec.forEach(c => hrefOf.set(c.id, `s${j}.xhtml#${c.id}`)))
  const manifest = sections
    .map((_, j) => `<item id="s${j}" href="s${j}.xhtml" media-type="application/xhtml+xml"/>`)
    .join('\n    ')
  const spine = sections.map((_, j) => `<itemref idref="s${j}"/>`).join('\n    ')
  const navList = chapters
    .map((c, i) => `<li><a href="${hrefOf.get(`c${i}`)}">${escapeXml(c.title)}</a></li>`)
    .join('\n      ')

  const opf = `<?xml version="1.0" encoding="utf-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">urn:lights:${encodeURIComponent(baseName)}</dc:identifier>
    <dc:title>${escapeXml(title)}</dc:title>
    <dc:language>und</dc:language>
    <meta property="dcterms:modified">1970-01-01T00:00:00Z</meta>
  </metadata>
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
    <item id="css" href="style.css" media-type="text/css"/>
    ${manifest}
  </manifest>
  <spine>
    ${spine}
  </spine>
</package>`

  const nav = `<?xml version="1.0" encoding="utf-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<head><title>目录</title></head>
<body>
  <nav epub:type="toc"><h1>目录</h1>
    <ol>
      ${navList}
    </ol>
  </nav>
</body>
</html>`

  const container = `<?xml version="1.0" encoding="utf-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>`

  // EPUB 只在内存里交给 foliate, 不落盘: 用 store (不压缩), 省掉每次开书的
  // deflate 和 foliate 读每一章时的 inflate (2MB 的 TXT 约省 200ms+ 主线程)
  const files: Record<string, Uint8Array> = {
    mimetype: strToU8('application/epub+zip'),
    'META-INF/container.xml': strToU8(container),
    'OEBPS/content.opf': strToU8(opf),
    'OEBPS/nav.xhtml': strToU8(nav),
    'OEBPS/style.css': strToU8(CSS),
  }
  sections.forEach((sec, j) => {
    const body = sec.map(c => `<section class="chapter" id="${c.id}">\n${c.html}\n</section>`).join('\n')
    files[`OEBPS/s${j}.xhtml`] = strToU8(chapterXhtml(sec[0].title, body))
  })

  const zipped = zipSync(files, { level: 0 })
  return { epub: new Blob([zipped.buffer as ArrayBuffer], { type: 'application/epub+zip' }), title }
}

/** Bibliography does not need section packing or a ZIP round trip. */
export async function readTextTitle(blob: Blob, fileName: string, format: 'txt' | 'md'): Promise<string> {
  const baseName = fileName.replace(/\.[^.]+$/, '')
  if (format === 'txt') return baseName
  if (format !== 'md') throw new Error('Unsupported text format')
  return splitMdChapters(await decodeText(blob), baseName)[0]?.title || baseName
}

type ConvertedText = { epub: Blob; title: string }
const CONVERTER_VERSION = `text-${TEXT_EPUB_LAYOUT}-1`
const CACHE_BYTES = 32 * 1024 * 1024
const IDB_CACHE_NAME = 'pagewise_txt_epub_cache'
const IDB_STORE_NAME = 'epubs'
const IDB_MAX_BYTES = 64 * 1024 * 1024
const IDB_MAX_ENTRIES = 5
const converted = new Map<Blob, { key: string; result: ConvertedText; bytes: number }>()
let converting = false

async function openTxtCacheDb(): Promise<IDBDatabase | null> {
  if (typeof indexedDB === 'undefined') return null
  return new Promise(resolve => {
    try {
      const req = indexedDB.open(IDB_CACHE_NAME, 1)
      req.onupgradeneeded = () => {
        const db = req.result
        if (!db.objectStoreNames.contains(IDB_STORE_NAME)) {
          db.createObjectStore(IDB_STORE_NAME, { keyPath: 'id' })
        }
      }
      req.onsuccess = () => resolve(req.result)
      req.onerror = () => resolve(null)
    } catch { resolve(null) }
  })
}

async function readTxtEpubIdb(cacheId: string): Promise<ConvertedText | null> {
  const db = await openTxtCacheDb()
  if (!db) return null
  try {
    return await new Promise<ConvertedText | null>(resolve => {
      const tx = db.transaction(IDB_STORE_NAME, 'readwrite')
      const store = tx.objectStore(IDB_STORE_NAME)
      const getReq = store.get(cacheId)
      getReq.onsuccess = () => {
        const rec = getReq.result as { id: string; title: string; bytes: ArrayBuffer; size: number; accessedAt: number } | undefined
        if (!rec || !(rec.bytes instanceof ArrayBuffer)) { resolve(null); return }
        rec.accessedAt = Date.now()
        store.put(rec)
        resolve({ epub: new Blob([rec.bytes], { type: 'application/epub+zip' }), title: rec.title })
      }
      getReq.onerror = () => resolve(null)
    })
  } catch { return null } finally { db.close() }
}

async function writeTxtEpubIdb(cacheId: string, res: ConvertedText): Promise<void> {
  if (res.epub.size > IDB_MAX_BYTES) return
  const db = await openTxtCacheDb()
  if (!db) return
  try {
    const bytes = await res.epub.arrayBuffer()
    await new Promise<void>(resolve => {
      const tx = db.transaction(IDB_STORE_NAME, 'readwrite')
      const store = tx.objectStore(IDB_STORE_NAME)
      const allReq = store.getAll()
      allReq.onsuccess = () => {
        const list = (allReq.result as Array<{ id: string; size: number; accessedAt: number }>)
          .filter(item => item.id !== cacheId)
          .sort((a, b) => a.accessedAt - b.accessedAt)
        let total = bytes.byteLength + list.reduce((s, x) => s + (x.size || 0), 0)
        while (list.length && (list.length >= IDB_MAX_ENTRIES || total > IDB_MAX_BYTES)) {
          const drop = list.shift()!
          total -= drop.size || 0
          store.delete(drop.id)
        }
        store.put({ id: cacheId, title: res.title, bytes, size: bytes.byteLength, accessedAt: Date.now() })
      }
      tx.oncomplete = () => resolve()
      tx.onerror = () => resolve()
    })
  } catch { /* ignore */ } finally { db.close() }
}

/** Blob identity is immutable; filename/format/version also participate in session reuse. */
export async function convertToEpub(blob: Blob, fileName: string, format: 'txt' | 'md', signal?: AbortSignal): Promise<ConvertedText> {
  if (signal?.aborted) throw new DOMException('Conversion cancelled', 'AbortError')
  if (format !== 'txt' && format !== 'md') throw new Error('Unsupported text format')
  if (blob.size > 64 * 1024 * 1024) throw new Error('Text file exceeds 64 MiB conversion budget')
  const key = JSON.stringify([fileName, format, CONVERTER_VERSION])
  const idbKey = `${fileName}|${format}|${blob.size}|${CONVERTER_VERSION}`
  const cached = converted.get(blob)
  if (cached?.key === key) {
    converted.delete(blob); converted.set(blob, cached)
    return cached.result
  }
  if (converting) throw new Error('Text conversion busy')
  converting = true
  try {
    if (format === 'txt' && blob.size >= 256 * 1024) {
      const persisted = await readTxtEpubIdb(idbKey)
      if (persisted && !signal?.aborted) return persisted
    }
    // Measured worker startup dominates tiny files; reserve off-thread conversion for heavy TXT.
    const result = format === 'md' || blob.size < 256 * 1024
      ? await convertToEpubLocal(blob, fileName, format)
      : await new Promise<ConvertedText>((resolve, reject) => {
        let worker: Worker | undefined
        let timer: ReturnType<typeof setTimeout> | undefined
        const cleanup = () => { clearTimeout(timer); signal?.removeEventListener('abort', abort); worker?.terminate() }
        const fail = (error: Error) => { cleanup(); reject(error) }
        const abort = () => fail(new DOMException('Conversion cancelled', 'AbortError'))
        try {
          worker = new Worker(new URL('./textEpub.worker.ts', import.meta.url), { type: 'module' })
          worker.onmessage = event => {
            const value = event.data
            if (value?.error) { fail(new Error(value.error)); return }
            if (!(value?.epub instanceof Blob) || typeof value.title !== 'string') { fail(new Error('Invalid text worker result')); return }
            cleanup(); resolve(value)
          }
          worker.onerror = () => fail(new Error('Text conversion worker failed'))
          worker.onmessageerror = () => fail(new Error('Text conversion worker message failed'))
          signal?.addEventListener('abort', abort, { once: true })
          timer = setTimeout(() => fail(new Error('Text conversion timeout')), 30000)
          worker.postMessage({ blob, fileName, format })
        } catch (error) { cleanup(); reject(error) }
      })
    if (signal?.aborted) throw new DOMException('Conversion cancelled', 'AbortError')
    if (format === 'txt' && blob.size >= 256 * 1024) {
      void writeTxtEpubIdb(idbKey, result)
    }
    const bytes = blob.size + result.epub.size
    if (bytes <= CACHE_BYTES) {
      converted.delete(blob)
      while (converted.size && (converted.size >= 2 || [...converted.values()].reduce((n, e) => n + e.bytes, 0) + bytes > CACHE_BYTES)) {
        converted.delete(converted.keys().next().value!)
      }
      converted.set(blob, { key, result, bytes })
    }
    return result
  } finally { converting = false }
}
