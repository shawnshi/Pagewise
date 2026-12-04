import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { readFileSync, realpathSync } from 'node:fs'
import { resolve } from 'node:path'
import { chromium } from 'playwright'
import { createServer } from './vite-isolated.mjs'
import { settingsDefaults } from '../src/stores/settings.ts'
import { onyxScribble } from '../src/services/onyxScribble.ts'

const readerRoot = resolve(import.meta.dirname, '..')
const browserPort = Number(process.env.FLICKER_BROWSER_PORT || 41879)

function readReaderFile(rel) {
  return readFileSync(resolve(readerRoot, rel), 'utf8')
}

function buildSyntheticPdf(pages = 4, repeats = 40) {
  const objects = [
    '<< /Type /Catalog /Pages 2 0 R >>',
    '',
    '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>',
  ]
  const kids = []
  for (let i = 0; i < pages; i++) {
    const pageObj = objects.length + 1
    const contentObj = pageObj + 1
    kids.push(`${pageObj} 0 R`)
    const lines = Array.from({ length: repeats }, (_, j) => `0 -14 Td (Line ${j + 1} on PDF page ${i + 1}) Tj `).join('')
    const stream = `BT /F1 14 Tf 40 760 Td (Page ${i + 1} heading) Tj ${lines} ET`
    objects.push(
      `<< /Type /Page /Parent 2 0 R /MediaBox [0 0 600 800] /Resources << /Font << /F1 3 0 R >> >> /Contents ${contentObj} 0 R >>`,
      `<< /Length ${stream.length} >>\nstream\n${stream}\nendstream`,
    )
  }
  objects[1] = `<< /Type /Pages /Kids [${kids.join(' ')}] /Count ${pages} >>`
  let source = '%PDF-1.4\n'
  const offsets = [0]
  for (let i = 0; i < objects.length; i++) {
    offsets.push(source.length)
    source += `${i + 1} 0 obj\n${objects[i]}\nendobj\n`
  }
  const start = source.length
  source += `xref\n0 ${objects.length + 1}\n0000000000 65535 f \n`
  source += offsets.slice(1).map(n => `${String(n).padStart(10, '0')} 00000 n \n`).join('')
  source += `trailer\n<< /Size ${objects.length + 1} /Root 1 0 R >>\nstartxref\n${start}\n%%EOF\n`
  return Array.from(Buffer.from(source, 'ascii'))
}

test('OnyxSdkBridge clears fast mode without black/white clear flash and skips redundant postInvalidate', () => {
  const bridge = readReaderFile('src-tauri/android/OnyxSdkBridge.kt')
  assert.match(bridge, /EpdController\.applyAppScopeUpdate\(\s*context\.packageName,\s*true,\s*false,\s*enumVal,\s*Int\.MAX_VALUE\s*\)/)
  assert.doesNotMatch(bridge, /EpdController\.clearAppScopeUpdate\(true\)/)
  assert.match(bridge, /EpdController\.clearAppScopeUpdate\(false\)/)
  assert.match(bridge, /if\s*\(!applied\)\s*targetView\?\.postInvalidate\(\)/)
})

test('EPUB ReaderView & useReadingModes suppress E-Ink animation even before software toggle and route page vs scroll turns cleanly', () => {
  const readerView = readReaderFile('src/views/ReaderView.vue')
  const modes = readReaderFile('src/composables/useReadingModes.ts')

  assert.match(readerView, /if\s*\(modes\.einkActive\.value\s*\|\|\s*modes\.einkDevice\)\s*view\.renderer\.removeAttribute\('animated'\)/)
  assert.match(readerView, /modes\.onRelocate\(\{\s*\.\.\.e\.detail,\s*reason:\s*reason\s*\?\?/)
  assert.match(modes, /function\s+scheduleEinkPageTurn\(\)/)
  assert.match(modes, /if\s*\(detail\?\.reason === 'scroll'\)\s*\{[\s\S]*?enterFastMode\('scroll', 'du'\)[\s\S]*?scheduleExitFastMode\(180\)[\s\S]*?\}\s*else if\s*\(detail\?\.reason === 'page'\)\s*\{\s*scheduleEinkPageTurn\(\)/)
})

test('onyxScribble skips disabled JNI sync on page turns and modals while preserving active sync transitions', () => {
  onyxScribble.resetForTest()
  const calls = []
  const host = {
    LightReadInsets: {
      configureScribble: (...args) => {
        calls.push(['config', ...args])
        return JSON.stringify({ active: Boolean(args[0]) })
      },
      setScribbleModalSuspended: suspended => {
        calls.push(['modal', suspended])
        return JSON.stringify({ active: false })
      },
    },
  }
  const limitRect = { left: 10, top: 20, right: 300, bottom: 500 }

  onyxScribble.configure({ enabled: false, limitRect: null, excludeRects: [] }, host)
  onyxScribble.configure({ enabled: false, limitRect, excludeRects: [] }, host)
  onyxScribble.setModalSuspended(true, host)
  onyxScribble.setModalSuspended(false, host)
  assert.equal(calls.length, 0, 'disabled scribble must never block UI thread on page turns or modals')

  onyxScribble.configure({ enabled: true, tool: 'fountain', strokeWidth: 3, limitRect, excludeRects: [] }, host)
  onyxScribble.configure({ enabled: true, tool: 'fountain', strokeWidth: 3, limitRect, excludeRects: [] }, host)
  assert.equal(calls.length, 1, 'identical active scribble config must deduplicate')
  assert.equal(calls[0][0], 'config')
  assert.equal(calls[0][1], true)

  onyxScribble.setModalSuspended(true, host)
  assert.deepEqual(calls.at(-1), ['modal', true])
  onyxScribble.setModalSuspended(false, host)
  assert.deepEqual(calls.at(-1), ['modal', false])

  onyxScribble.configure({ enabled: false, limitRect: null, excludeRects: [] }, host)
  onyxScribble.configure({ enabled: false, limitRect: null, excludeRects: [] }, host)
  assert.equal(calls.filter(c => c[0] === 'config').length, 2, 'disabling syncs once then stops spamming')
  assert.equal(calls.at(-1)[1], false)
})

let server
let browser
let origin

before(async () => {
  server = await createServer({
    root: readerRoot,
    logLevel: 'error',
    server: {
      host: '127.0.0.1',
      port: browserPort,
      strictPort: true,
      fs: { allow: [readerRoot, realpathSync(resolve(readerRoot, 'node_modules'))] },
    },
  })
  await server.listen()
  origin = `http://127.0.0.1:${server.httpServer.address().port}`
  browser = await chromium.launch({ headless: true, channel: 'msedge' })
}, { timeout: 60000 })

after(async () => {
  await browser?.close()
  await server?.close()
})

async function createIsolatedContext() {
  const ctx = await browser.newContext({ viewport: { width: 800, height: 600 }, deviceScaleFactor: 2 })
  await ctx.route('**/*', route => {
    const url = route.request().url()
    if (url.startsWith(`${origin}/__flicker-harness.html`)) {
      return route.fulfill({ contentType: 'text/html', body: '<!doctype html><html><body style="margin:0"></body></html>' })
    }
    const parsed = new URL(url)
    if (['http:', 'https:'].includes(parsed.protocol) && parsed.origin !== origin) {
      return route.abort()
    }
    return route.continue()
  })
  return ctx
}

test('Chromium EPUB Paginator keeps old section visible during load, avoids blank sentinels, memoizes background, and suppresses E-Ink touch drag', { timeout: 90000 }, async () => {
  const ctx = await createIsolatedContext()
  await ctx.addInitScript(() => {
    const orig = Element.prototype.attachShadow
    Element.prototype.attachShadow = function (init) {
      return orig.call(this, { ...init, mode: 'open' })
    }
  })
  const page = await ctx.newPage()
  const pageErrors = []
  page.on('pageerror', err => pageErrors.push(err.message))
  try {
    await page.goto(`${origin}/__flicker-harness.html`, { timeout: 60000 })
    const result = await page.evaluate(async () => {
      const { Paginator } = await import('/src/vendor/foliate/paginator.js')
      const paginator = new Paginator()
      paginator.style.width = '800px'
      paginator.style.height = '600px'
      paginator.setAttribute('max-inline-size', '9999px')
      document.body.appendChild(paginator)

      const makeSection = label => {
        const paras = Array.from({ length: 65 }, (_, i) => `<p>${label} paragraph ${i + 1} lorem ipsum dolor sit amet.</p>`).join('')
        const xhtml = `<?xml version="1.0" encoding="utf-8"?><html xmlns="http://www.w3.org/1999/xhtml"><head><style>body{font:18px/1.6 serif;margin:0}</style></head><body><h1>${label}</h1>${paras}</body></html>`
        return {
          linear: 'yes',
          size: xhtml.length,
          async load() {
            await new Promise(r => setTimeout(r, 60))
            return URL.createObjectURL(new Blob([xhtml], { type: 'application/xhtml+xml' }))
          },
          unload() {},
        }
      }

      const book = { dir: 'ltr', sections: [makeSection('Chapter One'), makeSection('Chapter Two')] }
      paginator.open(book)

      const root = paginator.shadowRoot
      const container = root.getElementById('container')
      const background = root.getElementById('background')

      let currentIndex = -1
      const sentinelRelocates = []
      paginator.addEventListener('relocate', ev => {
        currentIndex = ev.detail.index
        if (!paginator.scrolled && paginator.pages > 2) {
          if (paginator.page <= 0 || paginator.page >= paginator.pages - 1) {
            sentinelRelocates.push({ index: ev.detail.index, page: paginator.page, pages: paginator.pages, reason: ev.detail.reason })
          }
        }
      })

      await paginator.goTo({ index: 0, anchor: 0 })
      await new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r)))

      let bgClears = 0
      const bgObserver = new MutationObserver(records => {
        for (const rec of records) {
          if (rec.removedNodes.length > 0 && container.children.length > 0) bgClears++
        }
      })
      bgObserver.observe(background, { childList: true })

      let sampling = true
      let zeroVisibleFrames = 0
      let totalFrames = 0
      const sample = () => {
        if (!sampling) return
        totalFrames++
        const visibleViews = Array.from(container.children).filter(el => {
          const iframe = el.querySelector('iframe')
          return el.style.visibility !== 'hidden' && iframe && getComputedStyle(iframe).display !== 'none'
        })
        if (visibleViews.length === 0) zeroVisibleFrames++
        requestAnimationFrame(sample)
      }
      requestAnimationFrame(sample)

      let guard = 0
      while (currentIndex === 0 && guard < 20) {
        await paginator.next()
        guard++
      }
      const reachedChapterOne = currentIndex === 1
      await paginator.prev()
      const returnedToChapterZero = currentIndex === 0

      sampling = false
      bgObserver.disconnect()

      // E-Ink mode (animated omitted): 40px touch drag must not shift container.scrollLeft
      const scrollBeforeEinkDrag = container.scrollLeft
      const emitTouch = (type, x, y) => {
        const touch = new Touch({ identifier: 1, target: paginator, clientX: x, clientY: y, screenX: x, screenY: y })
        paginator.dispatchEvent(new TouchEvent(type, {
          touches: type === 'touchend' ? [] : [touch],
          changedTouches: [touch],
          bubbles: true,
          cancelable: true,
        }))
      }
      emitTouch('touchstart', 400, 300)
      emitTouch('touchmove', 360, 300)
      emitTouch('touchend', 360, 300)
      await new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r)))
      const scrollAfterEinkDrag = container.scrollLeft

      // LCD mode (animated set): 5px tap jitter below 12px threshold must not shift container.scrollLeft
      paginator.setAttribute('animated', '')
      const scrollBeforeSmallJitter = container.scrollLeft
      emitTouch('touchstart', 400, 300)
      emitTouch('touchmove', 395, 300)
      emitTouch('touchend', 395, 300)
      await new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r)))
      const scrollAfterSmallJitter = container.scrollLeft

      paginator.destroy()
      return {
        totalFrames,
        zeroVisibleFrames,
        sentinelRelocates,
        bgClears,
        reachedChapterOne,
        returnedToChapterZero,
        einkMoved: Math.abs(scrollAfterEinkDrag - scrollBeforeEinkDrag),
        jitterMoved: Math.abs(scrollAfterSmallJitter - scrollBeforeSmallJitter),
      }
    })
    assert.deepEqual(pageErrors, [])
    assert.ok(result.totalFrames > 0)
    assert.equal(result.reachedChapterOne, true)
    assert.equal(result.returnedToChapterZero, true)
    assert.equal(result.zeroVisibleFrames, 0, 'chapter load must keep previous view visible until swapped')
    assert.deepEqual(result.sentinelRelocates, [], 'page turns must never land on blank sentinel pages')
    assert.equal(result.bgClears, 0, 'identical background across turns must not clear #background')
    assert.equal(result.einkMoved, 0, 'E-Ink touchmove must not per-pixel scrollLeft drag')
    assert.equal(result.jitterMoved, 0, 'small tap jitter under 12px must not drag page')
  } finally {
    await ctx.close()
  }
})

test('Chromium PDF PdfReaderView paged turns render offscreen before swap and E-Ink discrete scroll avoids fast-mode flash', { timeout: 90000 }, async () => {
  const pdfBytes = buildSyntheticPdf(4, 40)

  // Case A: Paged mode — 0 blank .p-holder frames across pagedGoto transitions
  {
    const ctx = await createIsolatedContext()
    const initial = settingsDefaults()
    initial.pdf.renderer = 'mupdf'
    initial.pdf.mode = 'paged'
    initial.reader.portraitScroll = false
    initial.reader.flow = 'paginated'
    await ctx.addInitScript(state => {
      localStorage.setItem('lightread-settings', JSON.stringify(state))
    }, initial)
    const page = await ctx.newPage()
    const pageErrors = []
    page.on('pageerror', err => pageErrors.push(err.message))
    try {
      await page.goto(`${origin}/#/library`, { timeout: 60000 })
      const id = await page.evaluate(async bytes => {
        const { getStorage } = await import('/src/storage/index.ts')
        return (await getStorage()).addBook(
          { title: 'PDF flicker check', author: 'Fixture', format: 'pdf', fileName: 'flicker.pdf', addedAt: Date.now(), progress: 0, tags: [] },
          new Blob([new Uint8Array(bytes)], { type: 'application/pdf' }),
        )
      }, pdfBytes)

      await page.goto(`${origin}/#/read-pdf/${id}`, { timeout: 60000 })
      await page.waitForFunction(() => document.querySelector('[data-page="1"] .p-canvas canvas')?.width > 0, undefined, { timeout: 30000 })

      const res = await page.evaluate(async () => {
        const v = document.querySelector('.paper').__vueParentComponent.setupState
        await document.fonts.ready
        await v.renderPaged()

        let sampling = true
        let blankFrames = 0
        let sampleCount = 0
        const sample = () => {
          if (!sampling) return
          sampleCount++
          const holders = Array.from(document.querySelectorAll('.paged-box .p-holder'))
          if (holders.length === 0 || holders.some(h => !((h.querySelector('.p-canvas canvas')?.width ?? 0) > 0))) {
            blankFrames++
          }
          requestAnimationFrame(sample)
        }
        requestAnimationFrame(sample)

        await v.pagedGoto(2)
        await new Promise(r => requestAnimationFrame(r))
        const p2Canvas = document.querySelector('[data-page="2"] .p-canvas canvas')?.width ?? 0
        await v.pagedGoto(3)
        await new Promise(r => requestAnimationFrame(r))
        const p3Canvas = document.querySelector('[data-page="3"] .p-canvas canvas')?.width ?? 0
        await v.pagedGoto(1)
        await new Promise(r => requestAnimationFrame(r))
        sampling = false

        await Promise.allSettled([v.pagedGoto(2), v.applyZoom(1.25), v.pagedGoto(4)])
        await new Promise(r => setTimeout(r, 80))
        const settledPage = v.currentPage
        const settledCanvas = document.querySelector(`[data-page="${settledPage}"] .p-canvas canvas`)?.width ?? 0
        return { blankFrames, sampleCount, p2Canvas, p3Canvas, settledPage, settledCanvas, error: v.error }
      })

      assert.deepEqual(pageErrors, [])
      assert.equal(res.error, '')
      assert.ok(res.sampleCount > 0)
      assert.ok(res.p2Canvas > 0)
      assert.ok(res.p3Canvas > 0)
      assert.equal(res.blankFrames, 0, 'pagedGoto must pre-render canvas before swapping .p-holder')
      assert.equal(res.settledPage, 4)
      assert.ok(res.settledCanvas > 0)
    } finally {
      await ctx.close()
    }
  }

  // Case B: E-Ink scroll mode — scrollByScreen triggers notifyPageTurn without entering DU fast mode
  {
    const ctx = await createIsolatedContext()
    const initial = settingsDefaults()
    initial.pdf.renderer = 'mupdf'
    initial.pdf.mode = 'scroll'
    initial.reader.portraitScroll = false
    initial.readingMode.eink.enabled = true
    await ctx.addInitScript(state => {
      localStorage.setItem('lightread-settings', JSON.stringify(state))
    }, initial)
    const page = await ctx.newPage()
    const pageErrors = []
    page.on('pageerror', err => pageErrors.push(err.message))
    try {
      await page.goto(`${origin}/#/library`, { timeout: 60000 })
      const id = await page.evaluate(async bytes => {
        const { getStorage } = await import('/src/storage/index.ts')
        return (await getStorage()).addBook(
          { title: 'PDF eink scroll check', author: 'Fixture', format: 'pdf', fileName: 'flicker-scroll.pdf', addedAt: Date.now(), progress: 0, tags: [] },
          new Blob([new Uint8Array(bytes)], { type: 'application/pdf' }),
        )
      }, pdfBytes)

      await page.goto(`${origin}/#/read-pdf/${id}`, { timeout: 60000 })
      await page.waitForFunction(() => document.querySelector('[data-page="1"] .p-canvas canvas')?.width > 0, undefined, { timeout: 30000 })
      await page.waitForTimeout(250)

      const calls = await page.evaluate(async () => {
        window.__epdCalls = []
        window.LightReadInsets = {
          configureEpdGcInterval: () => '{}',
          getEpdStatus: () => '{}',
          notifyEpdPageTurn: () => {
            window.__epdCalls.push(['notifyEpdPageTurn'])
            return '{}'
          },
          setEpdFastMode: (enabled, scene, mode) => {
            window.__epdCalls.push(['setEpdFastMode', enabled, scene, mode])
            return '{}'
          },
          scheduleEpdFastExit: ms => {
            window.__epdCalls.push(['scheduleEpdFastExit', ms])
          },
          repaintEpd: mode => {
            window.__epdCalls.push(['repaintEpd', mode])
            return '{}'
          },
        }
        const v = document.querySelector('.paper').__vueParentComponent.setupState
        await v.applyZoom(2)
        await new Promise(r => setTimeout(r, 220))
        window.__epdCalls.length = 0
        v.scrollByScreen(1)
        await new Promise(r => setTimeout(r, 240))
        return window.__epdCalls.slice()
      })

      assert.deepEqual(pageErrors, [])
      assert.ok(calls.some(c => c[0] === 'notifyEpdPageTurn'), 'discrete scroll page turn must call notifyEpdPageTurn')
      assert.ok(!calls.some(c => c[0] === 'setEpdFastMode' && c[1] === true), 'discrete scroll page turn must not enter DU fast mode')
      assert.ok(!calls.some(c => c[0] === 'scheduleEpdFastExit'), 'discrete scroll page turn must not schedule fast mode exit')
    } finally {
      await ctx.close()
    }
  }
})
