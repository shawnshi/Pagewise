import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import {
  chunkTextBlocks,
  MemoryHybridIndex,
  quantizeVectorToInt8,
  tokenizeHybrid,
} from '../src/services/knowledgeIndex.ts'
import {
  formatRetrievedEvidenceBlocks,
  verifyAndSanitizeCitations,
  verifyQuoteAnchor,
} from '../src/services/citationGuard.ts'
import {
  deleteOfflineAiTask,
  drainOfflineAiQueue,
  enqueueOfflineAiTask,
  listOfflineAiTasks,
} from '../src/services/aiTaskQueue.ts'
import {
  createDwellPrefetchController,
  shouldShowCatchUpBanner,
} from '../src/services/predictivePrefetch.ts'

const READER_ROOT = fileURLToPath(new URL('..', import.meta.url))
const read = rel => readFileSync(join(READER_ROOT, rel), 'utf8')

test('R2-S3: chunkTextBlocks, CJK bigram tokenization, BM25 ranking, and Int8 vector RRF', () => {
  const toks = tokenizeHybrid('电子病历与DRG控费')
  assert.ok(toks.includes('电子'))
  assert.ok(toks.includes('病历'))
  assert.ok(toks.includes('drg'))

  const chunks = chunkTextBlocks({
    bookId: 'b-chunk',
    format: 'epub',
    spineIndex: 1,
    chapter: '第一章',
    locatorBase: 'spine:1',
    text: '第一句说明系统边界。第二句说明数据治理要求。第三句阐述互联互通五乙指标。'.repeat(20),
    minChars: 120,
    maxChars: 240,
  })
  assert.ok(chunks.length >= 3)
  assert.ok(chunks.every(c => c.text.length <= 250 && c.charHash.length === 8))

  const idx = new MemoryHybridIndex()
  const { vectorI8: qVec } = quantizeVectorToInt8([0.9, 0.2, -0.3, 0.8])
  const { vectorI8: lowVec } = quantizeVectorToInt8([-0.8, 0.1, 0.9, -0.4])
  idx.upsert([
    {
      id: 'c1', bookId: 'b1', spineIndex: 1, blockIndex: 0, pageNumber: 1,
      chapter: 'Ch.1', locator: 'spine:1:0', text: '医疗系统架构与数据库事务',
      charHash: 'h1', vectorI8: lowVec,
    },
    {
      id: 'c2', bookId: 'b1', spineIndex: 1, blockIndex: 1, pageNumber: 2,
      chapter: 'Ch.1', locator: 'spine:1:1', text: '医疗系统解耦与知识检索',
      charHash: 'h2', vectorI8: qVec,
    },
  ])
  const hits = idx.search({ query: '医疗系统', bookId: 'b1', queryVectorI8: qVec, limit: 2 })
  assert.equal(hits[0].chunkId, 'c2')
})

test('R2-S3: hard spoiler horizon excludes unread chapters and pages before scoring', () => {
  const idx = new MemoryHybridIndex()
  idx.upsert([
    { id: 's1', bookId: 'b1', spineIndex: 1, blockIndex: 0, pageNumber: 5, chapter: 'Ch.1', locator: 'spine:1:0', text: '主角发现密室钥匙。', charHash: 'a' },
    { id: 's2', bookId: 'b1', spineIndex: 1, blockIndex: 8, pageNumber: 12, chapter: 'Ch.1', locator: 'spine:1:8', text: '密室钥匙藏于书架后。', charHash: 'b' },
    { id: 's3', bookId: 'b1', spineIndex: 4, blockIndex: 0, pageNumber: 99, chapter: 'Ch.4', locator: 'spine:4:0', text: '结局：密室钥匙揭示真相。', charHash: 'c' },
  ])
  const epubHits = idx.search({ query: '密室钥匙', bookId: 'b1', horizon: { maxSpineIndex: 1, maxBlockIndex: 2 } })
  assert.deepEqual(epubHits.map(h => h.chunkId), ['s1'])

  const pdfHits = idx.search({ query: '密室钥匙', bookId: 'b1', horizon: { maxPageNumber: 20 } })
  assert.deepEqual(pdfHits.map(h => h.chunkId).sort(), ['s1', 's2'])
})

test('R2-S3: Citation Guard strips hallucinated refs and verifies quote spans within edit distance 1', () => {
  const refs = formatRetrievedEvidenceBlocks([
    { chunkId: 'c1', bookId: 'b1', chapter: 'Ch.1', locator: 'spine:1:0', spineIndex: 1, blockIndex: 0, pageNumber: 0, snippet: '电子病历六级强调闭环管理', score: 1, matchedTerms: [] },
    { chunkId: 'p3', bookId: 'b2', chapter: 'P3', locator: 'P3', spineIndex: 0, blockIndex: 0, pageNumber: 3, snippet: 'DRG 支付改革倒逼精细运营', score: 0.9, matchedTerms: [] },
  ])
  const result = verifyAndSanitizeCitations('见 [C1] 与 [C99]，另参 [p3] 和 [P404]。', refs)
  assert.deepEqual(result.verifiedRefs.map(r => r.ref), ['C1', 'P3'])
  assert.deepEqual(result.strippedRefs, ['C99', 'P404'])
  assert.ok(!result.sanitizedAnswer.includes('[C99]'))
  assert.ok(!result.sanitizedAnswer.includes('[P404]'))
  assert.ok(result.sanitizedAnswer.includes('[C1]'))

  assert.equal(verifyQuoteAnchor('电子病历六级强调闭环管理。', '电子病历六级强调闭环管理'), true)
  assert.equal(verifyQuoteAnchor('电子病历六级强调闭环管理。', '电子病历六级强调用环管理'), true)
  assert.equal(verifyQuoteAnchor('电子病历六级强调闭环管理。', '完全无关的虚假引文内容'), false)
})

test('R2-S3: offline AI task queue enqueue, list, drain, and delete', async () => {
  const task = await enqueueOfflineAiTask({ bookId: 'b-q', kind: 'question', payload: { question: '测试问题' } })
  const pending = await listOfflineAiTasks('pending')
  assert.ok(pending.some(t => t.id === task.id))

  const seen = []
  const stats = await drainOfflineAiQueue(async item => { seen.push(item.id) })
  assert.ok(seen.includes(task.id))
  assert.ok(stats.processed >= 1)

  const done = await listOfflineAiTasks('done')
  assert.ok(done.some(t => t.id === task.id))
  await deleteOfflineAiTask(task.id)
  const after = await listOfflineAiTasks()
  assert.ok(!after.some(t => t.id === task.id))
})

test('R2-S3: catch-up banner policy and dwell prefetch cancellation', async () => {
  const now = 1_700_000_000_000
  assert.equal(shouldShowCatchUpBanner({ lastReadAt: now - 3 * 86_400_000, progress: 0.4 }, now).show, false)
  assert.equal(shouldShowCatchUpBanner({ lastReadAt: now - 10 * 86_400_000, progress: 0.02 }, now).show, false)
  assert.equal(shouldShowCatchUpBanner({ lastReadAt: now - 10 * 86_400_000, progress: 0.98 }, now).show, false)
  const yes = shouldShowCatchUpBanner({ lastReadAt: now - 9 * 86_400_000, progress: 0.5 }, now)
  assert.equal(yes.show, true)
  assert.equal(yes.idleDays, 9)

  const fired = []
  const ctrl = createDwellPrefetchController({
    dwellMs: 25,
    canPrefetch: () => true,
    onPrefetch: k => { fired.push(k) },
  })
  ctrl.notifyLocationChange('ch1')
  ctrl.notifyLocationChange('ch2') // cancels ch1 before dwell completes
  await new Promise(r => setTimeout(r, 60))
  assert.deepEqual(fired, ['ch2'])
  ctrl.dispose()
})

test('R2 static architecture contracts: Rust commands, SQLite schema, three allowlists, and view wiring', () => {
  const libRs = read('src-tauri/src/lib.rs')
  assert.match(libRs, /compile_error!\("Pagewise supports Android only"\)/)
  for (const cmd of [
    'knowledge_index_upsert',
    'knowledge_index_search',
    'knowledge_index_stats',
    'knowledge_index_delete_book',
    'knowledge_index_verify_citations',
  ]) {
    assert.ok(libRs.includes(cmd), `lib.rs missing ${cmd}`)
  }

  const repo = read('src-tauri/android/NativeLibraryRepository.kt')
  assert.match(repo, /CREATE TABLE IF NOT EXISTS book_chunks/)
  assert.match(repo, /CREATE TABLE IF NOT EXISTS ai_task_queue/)
  const statePlugin = read('src-tauri/android/NativeStatePlugin.kt')
  const nativePagesRs = read('src-tauri/src/native_pages.rs')
  for (const cmd of ['aiQueueEnqueue', 'aiQueueList', 'aiQueueUpdate', 'aiQueueDelete']) {
    assert.ok(repo.includes(`"${cmd}"`), `repo missing ${cmd}`)
    assert.ok(statePlugin.includes(`"${cmd}"`), `NativeStatePlugin missing ${cmd}`)
    assert.ok(nativePagesRs.includes(`"${cmd}"`), `native_pages.rs missing ${cmd}`)
  }

  const reader = read('src/views/ReaderView.vue')
  assert.match(reader, /verifyAndSanitizeCitations/)
  assert.match(reader, /shouldShowCatchUpBanner/)
  assert.match(reader, /createDwellPrefetchController/)
  assert.match(reader, /enqueueOfflineAiTask/)

  const pdf = read('src/views/PdfReaderView.vue')
  assert.match(pdf, /knowledgeIndex\.upsert/)
  const pdfAi = read('src/components/PdfReadingAssistant.vue')
  assert.match(pdfAi, /verifyAndSanitizeCitations/)
  assert.match(pdfAi, /maxPageNumber: syncedPage\.value/)
})
