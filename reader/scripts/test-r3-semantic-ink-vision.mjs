import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import test from 'node:test'
import vm from 'node:vm'
import { fileURLToPath } from 'node:url'
import ts from 'typescript'
import { classifySemanticGesture, semanticGesturePrompt } from '../src/services/semanticInk.ts'
import { quantizeRgbaTo16Grayscale } from '../src/services/pdfVisionCrop.ts'

const READER_ROOT = fileURLToPath(new URL('..', import.meta.url))
const read = rel => readFileSync(join(READER_ROOT, rel), 'utf8')

test('R3-S1: classifySemanticGesture accurately distinguishes lasso, ?, [, wavy underline, and noise in < 3 ms', () => {
  // 1. Closed lasso circle in center of page
  const lasso = Array.from({ length: 24 }, (_, i) => {
    const a = (i / 24) * Math.PI * 2
    return { x: 0.45 + Math.cos(a) * 0.08, y: 0.45 + Math.sin(a) * 0.06, p: 0.5 }
  })
  lasso.push(lasso[0])
  const rLasso = classifySemanticGesture(lasso)
  assert.equal(rLasso.kind, 'lasso')
  assert.ok(rLasso.durationMs < 3, `lasso took ${rLasso.durationMs}ms`)

  // 2. Vertical bracket in right margin
  const bracket = Array.from({ length: 12 }, (_, i) => ({
    x: 0.91 + (i === 0 || i === 11 ? -0.01 : 0),
    y: 0.2 + i * 0.015,
    p: 0.5,
  }))
  const rBracket = classifySemanticGesture(bracket)
  assert.equal(rBracket.kind, 'margin_bracket')
  assert.equal(rBracket.side, 'right')
  assert.ok(rBracket.durationMs < 3)

  // 3. Question mark in left margin (upper hook curving right, returning down-left)
  const question = [
    { x: 0.06, y: 0.30, p: 0.5 },
    { x: 0.08, y: 0.28, p: 0.5 },
    { x: 0.11, y: 0.29, p: 0.5 },
    { x: 0.11, y: 0.32, p: 0.5 },
    { x: 0.09, y: 0.34, p: 0.5 },
    { x: 0.085, y: 0.36, p: 0.5 },
    { x: 0.085, y: 0.39, p: 0.5 },
  ]
  const rQuestion = classifySemanticGesture(question)
  assert.equal(rQuestion.kind, 'margin_question')
  assert.equal(rQuestion.side, 'left')
  assert.ok(rQuestion.durationMs < 3)

  // 4. Wavy underline across main text
  const wavy = Array.from({ length: 28 }, (_, i) => ({
    x: 0.2 + i * 0.02,
    y: 0.55 + Math.sin(i * 1.1) * 0.015,
    p: 0.5,
  }))
  const rWavy = classifySemanticGesture(wavy)
  assert.equal(rWavy.kind, 'wavy_underline')
  assert.ok(rWavy.durationMs < 3)

  // 5. Short noise dot
  const noise = [
    { x: 0.5, y: 0.5, p: 0.5 },
    { x: 0.502, y: 0.501, p: 0.5 },
  ]
  assert.equal(classifySemanticGesture(noise).kind, 'none')

  for (const kind of ['lasso', 'margin_question', 'margin_bracket', 'wavy_underline']) {
    assert.ok(semanticGesturePrompt(kind, 'sample', 'zh').length > 4)
    assert.ok(semanticGesturePrompt(kind, 'sample', 'en').length > 4)
  }
})

test('R3-S2: quantizeRgbaTo16Grayscale maps pixels to step-17 Carta 16-level grayscale preserving alpha', () => {
  const rgba = new Uint8ClampedArray([
    0, 0, 0, 255,
    255, 255, 255, 200,
    200, 100, 50, 128,
    123, 210, 18, 255,
  ])
  const q = quantizeRgbaTo16Grayscale(rgba)
  assert.equal(q.length, rgba.length)
  for (let i = 0; i < q.length; i += 4) {
    assert.equal(q[i], q[i + 1])
    assert.equal(q[i + 1], q[i + 2])
    assert.equal(q[i] % 17, 0)
    assert.equal(q[i + 3], rgba[i + 3])
  }
})

test('R3-S2: buildMultimodalVisionMessages produces OpenAI/Gemini-compatible text + image_url payload', () => {
  const aiSrc = read('src/services/ai.ts')
  const start = aiSrc.indexOf('export function buildMultimodalVisionMessages')
  assert.ok(start >= 0, 'ai.ts must export buildMultimodalVisionMessages')
  const end = aiSrc.indexOf('export function buildReaderMessages', start)
  const slice = aiSrc.slice(start, end > start ? end : aiSrc.length).split('/**')[0]
  const transpiled = ts.transpileModule(slice, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText
  const exports = {}
  vm.runInNewContext(transpiled, { exports })
  const buildMultimodalVisionMessages = exports.buildMultimodalVisionMessages

  const msgs = buildMultimodalVisionMessages({
    bookTitle: '新古文观止',
    pageNumber: 12,
    question: '解读这段竖排原文',
    imageDataUrl: 'data:image/png;base64,iVBORw0KGgo=',
    excerpt: '臣闻',
    language: 'zh',
  })
  assert.equal(msgs.length, 2)
  assert.equal(msgs[0].role, 'system')
  assert.equal(msgs[1].role, 'user')
  assert.ok(Array.isArray(msgs[1].content))
  assert.equal(msgs[1].content[0].type, 'text')
  assert.equal(msgs[1].content[1].type, 'image_url')
  assert.equal(msgs[1].content[1].image_url.url, 'data:image/png;base64,iVBORw0KGgo=')
})

test('R3 static architecture contracts: semantic pen mode, side-button split, vision crop & margin column', () => {
  const scribble = read('src/services/onyxScribble.ts')
  assert.match(scribble, /'semantic'/)
  assert.match(scribble, /this\.tool !== 'semantic'/)

  const ink = read('src/components/OnyxInkLayer.vue')
  assert.match(ink, /barrelErasing/)
  assert.match(ink, /sideButtonSemantic/)
  assert.match(ink, /data-testid="ink-tool-semantic"/)
  assert.match(ink, /emit\('semantic-gesture'/)

  const pdf = read('src/views/PdfReaderView.vue')
  assert.match(pdf, /handlePdfSemanticGesture/)
  assert.match(pdf, /EditorialMarginColumn/)
  assert.match(pdf, /cropPdfRegionToGrayscalePng/)

  const reader = read('src/views/ReaderView.vue')
  assert.match(reader, /handleEpubSemanticGesture/)
  assert.match(reader, /EditorialMarginColumn/)
})
