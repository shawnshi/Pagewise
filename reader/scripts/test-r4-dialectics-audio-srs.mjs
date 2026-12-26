import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import test from 'node:test'
import vm from 'node:vm'
import { fileURLToPath } from 'node:url'
import ts from 'typescript'
import {
  buildCrossBookDialecticalMatrix,
  buildSocraticSparringPrompt,
  sanitizeDialecticalMatrix,
} from '../src/services/crossBookDialectics.ts'
import {
  generateAudioBriefingScript,
  toNativeSpeechFeed,
} from '../src/services/audioBriefing.ts'
import {
  extractSrsCardsFromAnnotationsAndArtifacts,
  getDailyRecallBatch,
  scheduleFsrsReview,
} from '../src/services/srsMemory.ts'

const READER_ROOT = fileURLToPath(new URL('..', import.meta.url))
const read = rel => readFileSync(join(READER_ROOT, rel), 'utf8')

function loadAcademicExportHelpers() {
  const source = read('src/services/academicExport.ts')
  const transpiled = ts.transpileModule(source, {
    compilerOptions: {
      module: ts.ModuleKind.CommonJS,
      target: ts.ScriptTarget.ES2022,
    },
  }).outputText
  const mod = { exports: {} }
  const sandbox = {
    module: mod,
    exports: mod.exports,
    require(specifier) {
      if (specifier === './archiveExport') {
        return {
          exportBytesToDevice: async () => 'saved',
          exportTextToDevice: async () => 'saved',
        }
      }
      throw new Error(`Unexpected require: ${specifier}`)
    },
  }
  vm.runInNewContext(transpiled, sandbox, { filename: 'academicExport.ts' })
  return mod.exports
}

test('R4-S1: crossBookDialectics enforces L0 privacy fence, strips hallucinated refs/bookIds, and supports local fallback', async () => {
  const books = [
    { id: 'b1', title: '系统思考', author: '梅多斯' },
    { id: 'b2', title: '精益医院', author: '格拉班' },
    { id: 'b3', title: '机密病历分析', author: '内部' },
  ]

  const searchFn = async () => [
    { chunkId: 'k1', bookId: 'b1', chapter: '第2章', locator: 'loc-b1-1', snippet: '延迟反馈会导致库存与决策剧烈震荡。', score: 0.92 },
    { chunkId: 'k2', bookId: 'b2', chapter: '第4章', locator: 'loc-b2-1', snippet: '消除流程等待与返工能够缩短急诊周转周期。', score: 0.88 },
    { chunkId: 'k3', bookId: 'b3', chapter: '第1章', locator: 'loc-b3-1', snippet: '不应外传的 L0 敏感内容。', score: 0.99 },
  ]

  const privacyLevelForBook = id => (id === 'b3' ? 'L0' : 'L2')

  // AI mode with hallucinated bookId & ref
  let seenPrompt = ''
  const aiMatrix = await buildCrossBookDialecticalMatrix({
    topic: '反馈与效率',
    books,
    privacyLevelForBook,
    deps: {
      searchFn,
      isAiConfigured: () => true,
      callAi: async prompt => {
        seenPrompt = prompt
        return JSON.stringify({
          consensus: ['两本书都指出流程延迟会放大系统损耗。'],
          tensions: [
            {
              dimension: '切入尺度',
              positions: [
                { bookId: 'b1', stance: '强调反馈回路结构。', evidenceRefs: ['C1', 'C999'] },
                { bookId: 'b2', stance: '强调现场浪费消除。', evidenceRefs: ['C2'] },
                { bookId: 'ghost-book', stance: '幻觉书目立场。', evidenceRefs: ['C1'] },
                { bookId: 'b1', stance: '跨书错绑引用。', evidenceRefs: ['C2'] },
                { bookId: 'b2', stance: '无有效引用。', evidenceRefs: ['FAKE'] },
              ],
            },
          ],
          openQuestions: ['如何在急诊现场同时缩短反馈延迟与保障安全冗余？'],
        })
      },
    },
  })

  assert.equal(aiMatrix.mode, 'ai')
  assert.ok(!seenPrompt.includes('不应外传的 L0 敏感内容'), 'L0 book leaked into AI prompt')
  assert.ok(!seenPrompt.includes('b3'), 'L0 bookId leaked into AI prompt')
  assert.equal(aiMatrix.evidence.length, 2)
  assert.equal(aiMatrix.tensions.length, 1)
  assert.equal(aiMatrix.tensions[0].positions.length, 2)
  assert.deepEqual(aiMatrix.tensions[0].positions[0].evidenceRefs, ['C1'])
  assert.deepEqual(aiMatrix.tensions[0].positions[1].evidenceRefs, ['C2'])

  // Direct sanitizer test
  const sanitized = sanitizeDialecticalMatrix(
    {
      consensus: ['合法共识'],
      tensions: [{ dimension: 'D', positions: [{ bookId: 'unknown', stance: 'bad', evidenceRefs: ['C1'] }] }],
    },
    aiMatrix.evidence,
  )
  assert.equal(sanitized.tensions.length, 0)

  // Local offline fallback when AI unconfigured
  const localMatrix = await buildCrossBookDialecticalMatrix({
    topic: '反馈与效率',
    books,
    privacyLevelForBook,
    deps: { searchFn, isAiConfigured: () => false },
  })
  assert.equal(localMatrix.mode, 'local')
  assert.equal(localMatrix.evidence.length, 2)
  assert.equal(localMatrix.tensions[0].positions.length, 2)

  // Socratic sparring prompt grounding
  const spar = buildSocraticSparringPrompt({
    claim: '只要加快信息同步，就能解决全部协作冲突。',
    bookTitle: '系统思考',
    counterHits: aiMatrix.evidence.slice(1),
    language: 'zh',
  })
  assert.ok(spar.userPrompt.includes('[C2]'))
  assert.ok(spar.userPrompt.includes('精益医院'))
  assert.ok(spar.systemPrompt.includes('严禁编造'))
})

test('R4-S2: audioBriefing generates dual-voice dialogue scripts and streams via NativeSpeechFeed', async () => {
  const aiScript = await generateAudioBriefingScript({
    title: '系统思考',
    sourceChunks: [{ text: '存量具有惯性，流量决定变化速率。', locator: 'loc-1' }],
    annotations: [{ text: '调节回路往往带有延迟。', note: '医保控费也有类似滞后效应。', cfi: 'loc-2' }],
    mode: 'chapter',
    language: 'zh',
    allowAi: true,
    deps: {
      isAiConfigured: () => true,
      callAi: async () =>
        JSON.stringify([
          { speaker: 'host', text: '今天我们聚焦存量与流量的区别。', citationRef: 'S1' },
          { speaker: 'critic', text: '但在医院床位管理里，延迟反馈会不会导致误判？', citationRef: 'A1' },
          { speaker: 'host', text: '确实需要用前瞻指标缓冲调节回路的震荡。', citationRef: 'S1' },
        ]),
    },
  })

  assert.equal(aiScript.modeUsed, 'ai')
  assert.equal(aiScript.turns.length, 3)
  assert.equal(aiScript.turns[0].speaker, 'host')
  assert.equal(aiScript.turns[1].speaker, 'critic')
  assert.ok(aiScript.plainTranscript.includes('[主持人]'))
  assert.ok(aiScript.plainTranscript.includes('[追问者]'))
  assert.ok(aiScript.estimatedMinutes >= 1)

  // Local fallback when allowAi is false (e.g., L0 privacy fence)
  let calledAi = false
  const localScript = await generateAudioBriefingScript({
    title: '私密文档',
    sourceChunks: [{ text: '本地导读段落一。' }],
    annotations: [{ text: '核心批注', note: '再检查边界条件。' }],
    allowAi: false,
    deps: {
      isAiConfigured: () => true,
      callAi: async () => {
        calledAi = true
        return '[]'
      },
    },
  })
  assert.equal(calledAi, false)
  assert.equal(localScript.modeUsed, 'local')
  assert.ok(localScript.turns.length >= 4)

  // Streaming NativeSpeechFeed adapter
  const feed = toNativeSpeechFeed(aiScript.turns)
  assert.equal(feed.streaming, true)
  assert.equal(feed.expectedUnits, 3)
  assert.equal(feed.startKey?.(), 'turn-1')
  const records = []
  while (true) {
    const rec = await feed.next()
    if (!rec) break
    records.push(rec)
  }
  assert.equal(records.length, 3)
  assert.equal(records[0].sectionEnd, false)
  assert.equal(records[2].sectionEnd, true)
  assert.ok(records[0].text.includes('主持人'))
})

test('R4-S3: FSRS-lite scheduler guarantees strict monotonicity (1 < 2 < 3 < 4), lapse reset, and Daily 3-Card batching', () => {
  const now = 1_700_000_000_000
  const baseCard = {
    id: 'ann:1',
    bookId: 'b1',
    bookTitle: '系统思考',
    front: '延迟回路会引发震荡',
    back: '需要提前监测流量变化',
    locator: 'epubcfi(/6/2)',
    stability: 1.0,
    difficulty: 5.0,
    reps: 0,
    lapses: 0,
    dueAt: now,
    lastReviewAt: 0,
    updatedAt: now,
  }

  for (const state of [
    baseCard,
    { ...baseCard, stability: 4.5, difficulty: 3.2, reps: 3 },
    { ...baseCard, stability: 12.0, difficulty: 8.5, reps: 5 },
  ]) {
    const r1 = scheduleFsrsReview(state, 1, now)
    const r2 = scheduleFsrsReview(state, 2, now)
    const r3 = scheduleFsrsReview(state, 3, now)
    const r4 = scheduleFsrsReview(state, 4, now)
    assert.ok(
      r1.intervalDays < r2.intervalDays &&
        r2.intervalDays < r3.intervalDays &&
        r3.intervalDays < r4.intervalDays,
      `Intervals not strictly monotonic: ${r1.intervalDays}, ${r2.intervalDays}, ${r3.intervalDays}, ${r4.intervalDays}`,
    )
    assert.equal(r1.card.reps, 0)
    assert.equal(r1.card.lapses, state.lapses + 1)
    assert.equal(r3.card.reps, state.reps + 1)
  }

  const extracted = extractSrsCardsFromAnnotationsAndArtifacts(
    { id: 'b1', title: '系统思考' },
    [
      { id: 'a1', bookId: 'b1', text: '引文一', note: '笔记一', cfi: 'loc-1' },
      { id: 'a2', bookId: 'b1', text: '引文二', cfi: 'loc-2' },
    ],
    [{ id: 'art1', bookId: 'b1', title: '综述卡片', bodyMarkdown: '核心结论总结' }],
    now,
  )
  assert.equal(extracted.length, 3)

  const batch = getDailyRecallBatch(
    [
      { ...baseCard, id: 'c4', dueAt: now + 10_000 },
      { ...baseCard, id: 'c3', dueAt: now - 1_000 },
      { ...baseCard, id: 'c1', dueAt: now - 9_000 },
      { ...baseCard, id: 'c2', dueAt: now - 5_000 },
      { ...baseCard, id: 'c0', dueAt: now - 12_000 },
    ],
    3,
    now,
  )
  assert.deepEqual(
    batch.map(c => c.id),
    ['c0', 'c1', 'c2'],
  )
})

test('R4-S3: academicExport emits pagewise:// deep links, monochrome ink SVG, and Obsidian Knowledge Bundle', () => {
  const academic = loadAcademicExportHelpers()
  const book = {
    id: 'book-123',
    title: '系统思考',
    author: '梅多斯',
    format: 'epub',
    tags: ['系统论'],
  }

  assert.equal(
    academic.buildPagewiseDeepLink('book-123', 'epubcfi(/6/4!/4/2)'),
    'pagewise://read/book-123?loc=epubcfi(%2F6%2F4!%2F4%2F2)',
  )

  const svg = academic.formatInkStrokesSvg(
    [{ width: 3, points: [{ x: 0.1, y: 0.2 }, { x: 0.5, y: 0.4 }, { x: 0.8, y: 0.6 }] }],
    400,
    300,
  )
  assert.ok(svg.startsWith('<svg xmlns="http://www.w3.org/2000/svg"'))
  assert.ok(svg.includes('fill="#FFFFFF"'))
  assert.ok(svg.includes('stroke="#000000"'))
  assert.ok(svg.includes('M40.0,60.0 L200.0,120.0 L320.0,180.0'))

  const bundle = academic.formatObsidianKnowledgeBundle(
    book,
    [{ id: 'a1', bookId: 'book-123', kind: 'highlight', text: '存量决定系统行为', note: '关键概念', cfi: 'loc-1', createdAt: 1_700_000_000_000 }],
    [{ id: 'art1', kind: 'synthesis', title: '章节综述', bodyMarkdown: '核心要点汇总' }],
    [{ label: '批注草图', locator: 'loc-1', strokes: [{ points: [{ x: 0.2, y: 0.2 }, { x: 0.7, y: 0.7 }] }] }],
  )
  assert.ok(bundle.includes('pagewise_uri: "pagewise://read/book-123"'))
  assert.ok(bundle.includes('[在 Pagewise 中跳转](pagewise://read/book-123?loc=loc-1)'))
  assert.ok(bundle.includes('## AI 知识卡片与综述'))
  assert.ok(bundle.includes('## 手写墨迹速写（SVG）'))
  assert.ok(bundle.includes('<svg xmlns="http://www.w3.org/2000/svg"'))
})

test('R4-S4: Rust, Kotlin, and TypeScript whitelists and pure-UI NativeKnowledgeSheet contracts stay aligned', () => {
  const nativePagesRs = read('src-tauri/src/native_pages.rs')
  const statePluginKt = read('src-tauri/android/NativeStatePlugin.kt')
  const repoKt = read('src-tauri/android/NativeLibraryRepository.kt')
  const dispatcherKt = read('src-tauri/android/NativeManagementDispatcher.kt')
  const actionsTs = read('src/services/nativeManagementActions.ts')
  const sheetKt = read('src-tauri/android/NativeKnowledgeSheet.kt')
  const controllerKt = read('src-tauri/android/NativePagesController.kt')

  for (const cmd of ['srsCardListDue', 'srsCardUpsert', 'srsCardReview', 'srsCardDelete']) {
    assert.ok(nativePagesRs.includes(`"${cmd}"`), `native_pages.rs missing ${cmd}`)
    assert.ok(statePluginKt.includes(`"${cmd}"`), `NativeStatePlugin.kt missing ${cmd}`)
    assert.ok(repoKt.includes(`"${cmd}"`), `NativeLibraryRepository.kt missing ${cmd}`)
  }
  assert.ok(repoKt.includes('CREATE TABLE IF NOT EXISTS srs_cards'), 'NativeLibraryRepository.kt missing srs_cards table')
  assert.ok(repoKt.includes('idx_srs_cards_due'), 'NativeLibraryRepository.kt missing idx_srs_cards_due index')

  for (const action of ['crossBookDialecticalMatrix', 'audioBriefingGenerate']) {
    assert.ok(dispatcherKt.includes(`"${action}"`), `NativeManagementDispatcher.kt missing ${action}`)
    assert.ok(actionsTs.includes(`${action}:`), `nativeManagementActions.ts missing ${action}`)
  }
  assert.ok(actionsTs.includes('obsidian_bundle'), 'nativeManagementActions.ts missing obsidian_bundle format')

  // NativeKnowledgeSheet stays 100% pure UI
  assert.ok(!/SharedPreferences|SQLiteDatabase|WebView\(|android\.webkit/.test(sheetKt), 'NativeKnowledgeSheet must remain pure UI')
  assert.ok(sheetKt.includes('fun openCrossBookDialectics('))
  assert.ok(sheetKt.includes('fun openAudioBriefing('))
  assert.ok(sheetKt.includes('fun openDailyRecallDeck('))
  assert.ok(sheetKt.includes('"obsidian_bundle"'))

  // NativePagesController wires all 3 sheets + reading-page Daily 3-Card strip
  assert.ok(controllerKt.includes('openCrossBookDialecticsSheet'))
  assert.ok(controllerKt.includes('openAudioBriefingSheet'))
  assert.ok(controllerKt.includes('openDailyRecallSheet'))
  assert.ok(controllerKt.includes('library.srsCardListDue'))
  assert.ok(controllerKt.includes('双声道导读'))
  assert.ok(controllerKt.includes('每日 3 卡记忆复盘'))
})
