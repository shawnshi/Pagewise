import assert from 'node:assert/strict'
import { existsSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import test from 'node:test'
import vm from 'node:vm'
import { fileURLToPath } from 'node:url'
import ts from 'typescript'
import {
  AiPrivacyFenceError,
  assertAiTransmissionAllowed,
  canTransmitAiScope,
  DEFAULT_BOOK_AI_PRIVACY,
  effectiveBookPrivacyLevel,
  normalizePerBookPrivacyMap,
  normalizePrivacyLevel,
  privacyLevelLabel,
} from '../src/services/aiPrivacyFence.ts'
import { AI_PROVIDERS, providerById } from '../src/services/aiProviders.ts'
import { buildContextualIntentChips } from '../src/services/aiContextChips.ts'
import { EinkStreamAggregator } from '../src/services/einkStreamAggregator.ts'

const READER_ROOT = fileURLToPath(new URL('..', import.meta.url))
const read = rel => readFileSync(join(READER_ROOT, rel), 'utf8')

test('R1-S1: four-tier AI privacy fence matrix and safe normalization', () => {
  assert.equal(DEFAULT_BOOK_AI_PRIVACY, 'L2')
  assert.equal(normalizePrivacyLevel('invalid'), 'L2')
  assert.equal(normalizePrivacyLevel(undefined, 'L1'), 'L1')
  assert.deepEqual(normalizePerBookPrivacyMap({ b1: 'L0', b2: 'L3', b3: 'bad' }), { b1: 'L0', b2: 'L3' })

  const matrix = {
    L0: { metadata_notes: false, excerpt: false, proactive: false },
    L1: { metadata_notes: true, excerpt: false, proactive: false },
    L2: { metadata_notes: true, excerpt: true, proactive: false },
    L3: { metadata_notes: true, excerpt: true, proactive: true },
  }
  for (const [level, expected] of Object.entries(matrix)) {
    for (const [scope, allowed] of Object.entries(expected)) {
      assert.equal(canTransmitAiScope(level, scope), allowed, `${level} -> ${scope}`)
    }
    assert.ok(privacyLevelLabel(level, 'zh').startsWith(level))
    assert.ok(privacyLevelLabel(level, 'en').startsWith(level))
  }

  const prefs = { aiPrivacyDefault: 'L2', aiPrivacyPerBook: { secret: 'L0', notesOnly: 'L1', openBook: 'L3' } }
  assert.equal(effectiveBookPrivacyLevel(prefs, 'unknown'), 'L2')
  assert.equal(effectiveBookPrivacyLevel(prefs, 'secret'), 'L0')
  assert.equal(effectiveBookPrivacyLevel(prefs, 'notesOnly'), 'L1')
  assert.equal(effectiveBookPrivacyLevel(prefs, 'openBook'), 'L3')

  assert.throws(
    () => assertAiTransmissionAllowed(prefs, 'secret', 'metadata_notes'),
    err => err instanceof AiPrivacyFenceError && err.code === 'privacy_fence_blocked',
  )
  assert.throws(
    () => assertAiTransmissionAllowed(prefs, 'notesOnly', 'excerpt'),
    err => err instanceof AiPrivacyFenceError && err.code === 'privacy_fence_blocked',
  )
  assert.equal(assertAiTransmissionAllowed(prefs, 'notesOnly', 'metadata_notes'), 'L1')
  assert.equal(assertAiTransmissionAllowed(prefs, 'openBook', 'proactive'), 'L3')
})

test('R1-S1: LAN self-hosted AI preset requires no API key while cloud presets stay HTTPS + key-required', () => {
  const lan = providerById('lan')
  assert.equal(lan.needsKey, false)
  assert.equal(lan.baseUrl, 'http://127.0.0.1:11434/v1')
  assert.ok(lan.models.length >= 1)
  const cloud = AI_PROVIDERS.filter(p => p.id !== 'lan')
  assert.equal(cloud.length, 4)
  for (const p of cloud) {
    assert.equal(p.needsKey, true)
    assert.ok(p.baseUrl.startsWith('https://'))
  }
})

test('R1-S1: backup credential scrubber removes API keys and proxy secrets without mutating input', () => {
  const backupSrc = read('src/services/backup.ts')
  const match = /export function stripSensitiveSettingsForBackup[\s\S]*?\n\}/.exec(backupSrc)
  assert.ok(match, 'backup.ts must export stripSensitiveSettingsForBackup')
  const transpiled = ts.transpileModule(match[0], {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText
  const exports = {}
  vm.runInNewContext(transpiled, { exports, structuredClone })
  const stripSensitiveSettingsForBackup = exports.stripSensitiveSettingsForBackup

  const input = {
    aiProvider: 'deepseek',
    aiApiKey: 'sk-active-secret',
    httpProxy: 'http://user:pass@127.0.0.1:7890',
    aiProfiles: {
      deepseek: { baseUrl: 'https://api.deepseek.com/v1', apiKey: 'sk-profile-1', model: 'deepseek-flash' },
      openai: { baseUrl: 'https://api.openai.com/v1', apiKey: 'sk-profile-2', model: 'gpt-6.1-sol' },
    },
    dailyGoalMinutes: 30,
  }
  const scrubbed = stripSensitiveSettingsForBackup(input)
  assert.equal(scrubbed.aiApiKey, '')
  assert.equal(scrubbed.httpProxy, '')
  assert.equal(scrubbed.aiProfiles.deepseek.apiKey, '')
  assert.equal(scrubbed.aiProfiles.openai.apiKey, '')
  assert.equal(scrubbed.dailyGoalMinutes, 30)
  // Original remains untouched
  assert.equal(input.aiApiKey, 'sk-active-secret')
})

test('R1-S3: contextual intent chips always return exactly 3 non-empty prompts across genres', () => {
  const cases = [
    { format: 'epub', language: 'zh' },
    { format: 'pdf', language: 'zh' },
    { format: 'epub', category: '古籍文学', language: 'zh' },
    { format: 'pdf', category: 'Medical Paper', language: 'en' },
    { format: 'epub', hasSelection: true, language: 'zh' },
    { format: 'pdf', hasSelection: true, language: 'en' },
  ]
  for (const input of cases) {
    const chips = buildContextualIntentChips(input)
    assert.equal(chips.length, 3)
    for (const chip of chips) {
      assert.ok(chip.id && chip.label.trim() && chip.prompt.trim())
    }
  }
})

test('R1-S3: EinkStreamAggregator uses dirty-rect pulse when targetEl is supplied and keeps DU fallback otherwise', () => {
  const prevWindow = globalThis.window
  const calls = []
  globalThis.window = {
    LightReadInsets: {
      setEpdFastMode: (enabled, scene, mode) => { calls.push(['fast', enabled, scene, mode]); return '{}' },
      pulseEpdDirtyRect: (x, y, w, h, mode) => { calls.push(['rect', x, y, w, h, mode]) },
      scheduleEpdOverlayRepaint: (mode, delay) => { calls.push(['overlay', mode, delay]) },
      repaintEpd: mode => { calls.push(['repaint', mode]); return '{}' },
    },
  }
  try {
    const fakeEl = { getBoundingClientRect: () => ({ left: 10, top: 20, width: 300, height: 240 }) }
    const chunks = []
    const aggRect = new EinkStreamAggregator({
      einkEnabled: true,
      mode: 'a2',
      maxBatchChars: 8,
      targetEl: () => fakeEl,
      onFlush: c => chunks.push(c),
    })
    aggRect.push('hello world')
    aggRect.complete()
    assert.equal(chunks.join(''), 'hello world')
    assert.ok(calls.some(c => c[0] === 'rect' && c[5] === 'a2'))
    assert.ok(!calls.some(c => c[0] === 'fast' && c[1] === true))
    assert.ok(calls.some(c => c[0] === 'overlay' && c[1] === 'regal'))

    calls.length = 0
    const aggFull = new EinkStreamAggregator({
      einkEnabled: true,
      mode: 'du',
      maxBatchChars: 8,
      onFlush: () => {},
    })
    aggFull.push('hello world')
    aggFull.complete()
    assert.ok(calls.some(c => c[0] === 'fast' && c[1] === true && c[3] === 'du'))
    assert.ok(calls.some(c => c[0] === 'repaint' && c[1] === 'regal'))
  } finally {
    if (prevWindow === undefined) delete globalThis.window
    else globalThis.window = prevWindow
  }
})

test('R1 static architecture contracts: vault, knowledge sheet, and wired D4/D6 modules', () => {
  assert.ok(existsSync(join(READER_ROOT, 'src-tauri/android/NativeCredentialVault.kt')))
  assert.ok(existsSync(join(READER_ROOT, 'src-tauri/android/NativeKnowledgeSheet.kt')))
  const prep = read('scripts/prepare-android-project.mjs')
  assert.match(prep, /NativeCredentialVault\.kt/)
  assert.match(prep, /NativeKnowledgeSheet\.kt/)
  const stateStore = read('src-tauri/android/NativeStateStore.kt')
  assert.match(stateStore, /NativeCredentialVault/)
  assert.match(stateStore, /scrubForPersistence/)
  assert.match(stateStore, /hydrateFromVault/)
  const readerView = read('src/views/ReaderView.vue')
  assert.match(readerView, /useEpubFootnotes/)
  assert.match(readerView, /useBilingualStage/)
  assert.match(readerView, /FootnoteCitationPopover/)
  const pdfView = read('src/views/PdfReaderView.vue')
  assert.match(pdfView, /usePdfCitationPeek/)
  assert.match(pdfView, /PdfCitationPeek/)
  const controller = read('src-tauri/android/NativePagesController.kt')
  assert.match(controller, /NativeKnowledgeSheet/)
  assert.match(controller, /openKnowledgeSearch/)
  const dispatcher = read('src-tauri/android/NativeManagementDispatcher.kt')
  for (const act of ['readingManagerCatchUp', 'readingManagerSynthesis', 'academicExportBook']) {
    assert.ok(dispatcher.includes(act), `dispatcher missing ${act}`)
  }
})
