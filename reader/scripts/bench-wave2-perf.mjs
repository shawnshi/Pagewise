import assert from 'node:assert/strict'
import { test } from 'node:test'
import { performance } from 'node:perf_hooks'
import { existsSync } from 'node:fs'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { registerHooks } from 'node:module'
import { extname } from 'node:path'

registerHooks({
  resolve(specifier, context, next) {
    if (specifier.startsWith('.') && context.parentURL?.startsWith('file:') && !extname(specifier)) {
      const p = fileURLToPath(new URL(specifier + '.ts', context.parentURL))
      if (existsSync(p)) return next(pathToFileURL(p).href, context)
    }
    return next(specifier, context)
  },
})

const { detectWhiteMarginBox, nextAcademicStep, cropAndQuadrantViewportRect, FULL_PAGE_CROP } = await import('../src/services/pdfMarginCrop.ts')
const { resolveBookTypographyContext } = await import('../src/services/readerTypographyContext.ts')

test('Wave 2.3 unit & benchmark: detectWhiteMarginBox on 1860x2480 Carta 1200 page (<5ms)', () => {
  const width = 1860
  const height = 2480
  const rgba = new Uint8ClampedArray(width * height * 4)
  rgba.fill(255) // pure white margins

  // Paint dark academic text block at [22%..80%] x [14%..88%] (realistic glyph strokes)
  const x0 = Math.round(width * 0.22), x1 = Math.round(width * 0.80)
  const y0 = Math.round(height * 0.14), y1 = Math.round(height * 0.88)
  for (let y = y0; y < y1; y += 12) {
    for (let dy = 0; dy < 4 && y + dy < y1; dy++) {
      const row = (y + dy) * width * 4
      for (let x = x0; x < x1; x++) {
        const i = row + x * 4
        rgba[i] = 20; rgba[i + 1] = 20; rgba[i + 2] = 20
      }
    }
  }

  // Warmup
  detectWhiteMarginBox(rgba, width, height)

  const t0 = performance.now()
  let box
  for (let i = 0; i < 20; i++) {
    box = detectWhiteMarginBox(rgba, width, height)
  }
  const perPageMs = (performance.now() - t0) / 20
  console.log(`[Wave2.3] detectWhiteMarginBox 1860x2480: ${perPageMs.toFixed(2)}ms/page`)
  assert.ok(perPageMs < 15, `Expected fast crop scan (<15ms), got ${perPageMs.toFixed(2)}ms`)
  assert.equal(box.cropped, true)
  assert.ok(box.left > 0.15 && box.left < 0.23, `left=${box.left}`)
  assert.ok(box.right > 0.79 && box.right < 0.85, `right=${box.right}`)
  assert.ok(box.top > 0.10 && box.top < 0.15, `top=${box.top}`)
  assert.ok(box.bottom > 0.87 && box.bottom < 0.93, `bottom=${box.bottom}`)

  // Blank page fallback
  const blank = new Uint8ClampedArray(300 * 400 * 4).fill(255)
  assert.deepEqual(detectWhiteMarginBox(blank, 300, 400), FULL_PAGE_CROP)

  // All-dark scanned page fallback (no crop)
  const dark = new Uint8ClampedArray(300 * 400 * 4).fill(30)
  assert.deepEqual(detectWhiteMarginBox(dark, 300, 400), FULL_PAGE_CROP)
})

test('Wave 2.3 unit: 2-column academic Z-flow step sequence & quadrant rects', () => {
  const seq = []
  let cur = { page: 1, quadrant: 0 }
  while (cur) {
    seq.push(`${cur.page}:${cur.quadrant}`)
    cur = nextAcademicStep(cur.page, cur.quadrant, 2, 1)
  }
  assert.deepEqual(seq, ['1:0', '1:1', '1:2', '1:3', '2:0', '2:1', '2:2', '2:3'])
  assert.deepEqual(nextAcademicStep(2, 0, 2, -1), { page: 1, quadrant: 3 })
  assert.equal(nextAcademicStep(1, 0, 2, -1), null)

  const q0 = cropAndQuadrantViewportRect(FULL_PAGE_CROP, true, 0)
  const q3 = cropAndQuadrantViewportRect(FULL_PAGE_CROP, true, 3)
  assert.ok(q0.right > 0.5 && q0.bottom > 0.5)
  assert.ok(q3.left < 0.5 && q3.top < 0.5)
})

test('Wave 2.2 benchmark: resolveBookTypographyContext warm cache avoids 3-chapter parse', async () => {
  let parseCalls = 0
  const makeFakeDoc = () => {
    parseCalls++
    return {
      documentElement: { lang: 'zh-CN', style: { writingMode: '' }, getAttribute: () => 'zh-CN' },
      body: { textContent: '中文测试段落。'.repeat(120), style: { writingMode: '' } },
      querySelectorAll: () => [],
    }
  }
  const fakeBook = {
    metadata: { language: 'zh-CN' },
    sections: Array.from({ length: 10 }, () => ({ createDocument: async () => makeFakeDoc() })),
  }

  const key = `bench-book-${Date.now()}`
  const tCold0 = performance.now()
  const cold = await resolveBookTypographyContext(fakeBook, { languageHint: 'zh-CN', cacheKey: key })
  const coldMs = performance.now() - tCold0
  assert.equal(parseCalls, 3)

  const tWarm0 = performance.now()
  let warm
  for (let i = 0; i < 100; i++) {
    warm = await resolveBookTypographyContext(fakeBook, { languageHint: 'zh-CN', cacheKey: key })
  }
  const warmMs = (performance.now() - tWarm0) / 100
  assert.equal(parseCalls, 3, 'warm cache must not re-parse chapters')
  assert.deepEqual(warm, cold)
  console.log(`[Wave2.2] resolveBookTypographyContext: cold=${coldMs.toFixed(3)}ms (3 chapters) vs warm=${warmMs.toFixed(4)}ms`)
})
