import assert from 'node:assert/strict'
import { test } from 'node:test'
import { existsSync, readFileSync } from 'node:fs'
import { registerHooks } from 'node:module'
import { extname } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

let activeOps = 0
let maxActiveOps = 0
const mockStorage = {
  async listBooks() { return [] },
  async getBook(id) { return { id, title: id, format: 'epub', tags: [], addedAt: 1 } },
  async updateBook(id) {
    activeOps++
    if (activeOps > maxActiveOps) maxActiveOps = activeOps
    await new Promise(r => setTimeout(r, 15))
    activeOps--
    if (id === 'b5') throw new Error('synthetic_write_fail')
  },
  async deleteBook(id) {
    activeOps++
    if (activeOps > maxActiveOps) maxActiveOps = activeOps
    await new Promise(r => setTimeout(r, 15))
    activeOps--
    if (id === 'b7') throw new Error('synthetic_delete_fail')
  },
}

registerHooks({
  resolve(specifier, context, next) {
    if (specifier.startsWith('.') && context.parentURL?.startsWith('file:') && !extname(specifier)) {
      const candidate = fileURLToPath(new URL(specifier + '.ts', context.parentURL))
      if (existsSync(candidate)) return next(pathToFileURL(candidate).href, context)
      const index = fileURLToPath(new URL(specifier + '/index.ts', context.parentURL))
      if (existsSync(index)) return next(pathToFileURL(index).href, context)
    }
    return next(specifier, context)
  },
  load(url, context, next) {
    if (url === new URL('../src/storage/index.ts', import.meta.url).href) {
      return {
        format: 'module',
        shortCircuit: true,
        source: 'export async function getStorage() { return globalThis.__wave3MockStorage }\nexport function isTauri() { return false }',
      }
    }
    return next(url, context)
  },
})

globalThis.__wave3MockStorage = mockStorage

const { renderAiMarkdown, sanitizeAiHtml } = await import('../src/services/aiMarkdown.ts')
const { createNativeManagementActions } = await import('../src/services/nativeManagementActions.ts')
const { createPinia } = await import('pinia')
const { useLibrary } = await import('../src/stores/library.ts')

test('Wave 3.3: renderAiMarkdown renders GFM Markdown cleanly', () => {
  const html = renderAiMarkdown([
    '# 标题一',
    '',
    '**加粗**与`行内代码`',
    '',
    '- 列表项 A',
    '- 列表项 B',
    '',
    '| 列1 | 列2 |',
    '| --- | --- |',
    '| v1 | v2 |',
    '',
    '[安全链接](https://example.com/doc)',
  ].join('\n'))

  assert.match(html, /<h1>标题一<\/h1>/)
  assert.match(html, /<strong>加粗<\/strong>/)
  assert.match(html, /<code>行内代码<\/code>/)
  assert.match(html, /<ul>[\s\S]*<li>列表项 A<\/li>/)
  assert.match(html, /<table>[\s\S]*<th>列1<\/th>/)
  assert.match(html, /<a href="https:\/\/example\.com\/doc" target="_blank" rel="noopener noreferrer">安全链接<\/a>/)
})

test('Wave 3.3: sanitizeAiHtml neutralizes XSS vectors, dangerous protocols, and inline handlers', () => {
  const dirty = [
    '<script>alert("xss")</script>',
    '<scr<script>evil()</script>ipt>alert(2)</script>',
    '<img src="x" onerror="alert(1)">',
    '<iframe src="https://evil.invalid">frame</iframe>',
    '<svg onload="alert(1)"><circle/></svg>',
    '<p onclick="alert(1)" style="position:fixed">safe text</p>',
    '<a href="javascript:alert(1)">bad1</a>',
    '<a href="  java\tscript:alert(2)">bad2</a>',
    '<a href="&#106;avascript:alert(3)">bad3</a>',
    '<a href="data:text/html,<script>1</script>">bad4</a>',
  ].join('\n')

  const clean = sanitizeAiHtml(dirty)
  assert.doesNotMatch(clean, /<script|<iframe|<img|<svg|onerror=|onload=|onclick=|style=|javascript:|data:/i)
  assert.match(clean, /<p>safe text<\/p>/)
  assert.match(clean, /<a>bad1<\/a>/)
  assert.match(clean, /<a>bad2<\/a>/)
  assert.match(clean, /<a>bad3<\/a>/)
  assert.match(clean, /<a>bad4<\/a>/)
})

test('Wave 3.1: library batch operations enforce concurrency limit <= 4 and exact failure reporting', async () => {
  const store = useLibrary(createPinia())
  const ids = Array.from({ length: 12 }, (_, i) => `b${i}`)
  store.books = ids.map(id => ({ id, title: id, author: 'A', format: 'epub', fileName: `${id}.epub`, tags: [], addedAt: 1, hasCover: false }))

  activeOps = 0
  maxActiveOps = 0
  const statusRes = await store.batchSetReadingStatus(ids, 'reading')
  assert.ok(maxActiveOps >= 2 && maxActiveOps <= 4, `expected concurrency <= 4, got ${maxActiveOps}`)
  assert.deepEqual(statusRes, { succeeded: 11, failed: 1, failedIds: ['b5'] })

  activeOps = 0
  maxActiveOps = 0
  const removeRes = await store.batchRemoveBooks(ids)
  assert.ok(maxActiveOps >= 2 && maxActiveOps <= 4, `expected concurrency <= 4, got ${maxActiveOps}`)
  assert.deepEqual(removeRes, { succeeded: 11, failed: 1, failedIds: ['b7'] })
})

test('Wave 3.1: nativeManagementActions registers all lazy handlers synchronously', () => {
  const actions = createNativeManagementActions()
  for (const key of [
    'recommendationsGet',
    'recommendationsAi',
    'recommendationsCancel',
    'recommendationsFeedback',
    'recommendationsClearFeedback',
    'recommendationsWanted',
    'bookIntroductionGenerate',
    'bookIntroductionSave',
    'bookIntroductionCancel',
    'classificationGet',
    'aiClassify',
    'classificationSave',
    'noteDraftList',
    'noteDraftGet',
    'noteDraftSave',
    'noteDraftDiscard',
  ]) {
    assert.equal(typeof actions[key], 'function', `${key} must be registered synchronously`)
  }
})

test('Wave 3.1: Rust fonts.rs and lib.rs offload blocking IO off IPC worker thread', () => {
  const fontsRs = readFileSync(new URL('../src-tauri/src/fonts.rs', import.meta.url), 'utf8')
  assert.match(fontsRs, /OnceLock<Vec<String>>/)
  assert.match(fontsRs, /pub async fn list_system_fonts/)
  assert.match(fontsRs, /spawn_blocking/)

  const libRs = readFileSync(new URL('../src-tauri/src/lib.rs', import.meta.url), 'utf8')
  assert.match(libRs, /async fn read_open_file/)
  assert.match(libRs, /spawn_blocking/)
})
