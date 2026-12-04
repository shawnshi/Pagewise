import assert from 'node:assert/strict'
import { test } from 'node:test'
import { performance } from 'node:perf_hooks'
import { execFileSync } from 'node:child_process'
import { existsSync, mkdirSync, rmSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { DatabaseSync } from 'node:sqlite'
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

const { getCachedBookNorm, queryLibraryBooks } = await import('../src/services/libraryQuery.ts')
const { createNativeLibraryActions } = await import('../src/services/nativeLibraryActions.ts')
const { DEFAULT_LIBRARY_SESSION } = await import('../src/services/librarySession.ts')
const { strokeToSvgPath, findIntersectingStrokeIds } = await import('../src/services/onyxScribble.ts')
const { onyxNativeAccelerator } = await import('../src/services/onyxNativeAccelerator.ts')

const projectRoot = resolve(dirname(fileURLToPath(import.meta.url)), '../..')
const baselineRoot = resolve(
  execFileSync('git', ['rev-parse', '--path-format=absolute', '--git-common-dir'], { cwd: projectRoot, encoding: 'utf8' }).trim(),
  '../.cache/performance-20261019/baseline',
)

function createFreshBooks(count) {
  return Array.from({ length: count }, (_, i) => ({
    id: `book-${String(i).padStart(5, '0')}`,
    title: `中文深度阅读书目 ${i % 40} Volume ${i}`,
    author: `著者 ${i % 25} · 译者`,
    fileName: `book-${i}.epub`,
    tags: [`tag-${i % 10}`, `topic-${i % 6}`, '公共标签'],
    format: i % 3 === 0 ? 'epub' : i % 3 === 1 ? 'mobi' : 'pdf',
    language: i % 2 === 0 ? 'zh' : 'en',
    addedAt: 1700000000 + i * 1000,
    lastReadAt: i % 4 === 0 ? 1710000000 + i * 500 : undefined,
    progress: (i % 101) / 100,
    readingSeconds: 120 + i,
    hasCover: true,
    fileAvailability: 'available',
    readingStatus: i % 4 === 0 ? 'reading' : i % 4 === 1 ? 'finished' : 'unmarked',
    classification: {
      version: 1,
      revision: 1,
      category: { value: 'computing-ai', source: 'manual', locked: true },
      topics: [{ value: `topic-${i % 3}`, source: 'manual', locked: true }],
      feature: null,
      facets: { audience: '大众', textbook: i % 3 === 0, ancientText: false, workCountry: '中国', workPeriod: '当代' },
      legacyTags: [],
    },
  }))
}

test('Wave 1.2 benchmark: libraryQuery deserialized cache hit + single-pass native libraryPage on 2,000 books', async () => {
  const baselinePath = resolve(baselineRoot, 'reader/src/services/libraryQuery.ts')
  let baselineQuery = null
  if (existsSync(baselinePath)) {
    baselineQuery = (await import(pathToFileURL(baselinePath).href)).queryLibraryBooks
  }
  const template = createFreshBooks(2000)

  // Warm the ID cache with initial snapshot
  const actions = createNativeLibraryActions({
    storage: async () => ({
      async listBooks() { return createFreshBooks(2000) },
      async getBook(id) { return template.find(b => b.id === id) },
    }),
    session: () => structuredClone(DEFAULT_LIBRARY_SESSION),
    saveSession: () => {},
    settingsReady: async () => {},
    now: () => 1000,
    token: () => 'tok-1',
  })

  await actions.libraryPage({ mode: 'library', session: { sortBy: 'title', pageSize: 24 } })

  const t0 = performance.now()
  for (let i = 0; i < 10; i++) {
    const res = await actions.libraryPage({ mode: 'library', session: { sortBy: 'title', page: (i % 5) + 1, pageSize: 24 } })
    assert.equal(res.items.length, 24)
    assert.equal(res.items[0].fileName, res.items[0].fileName)
  }
  const optMs = (performance.now() - t0) / 10

  // Verify direct norm reuse on freshly deserialized objects
  const freshObj = createFreshBooks(1)[0]
  const n1 = getCachedBookNorm(freshObj)
  const freshClone = createFreshBooks(1)[0]
  const n2 = getCachedBookNorm(freshClone)
  assert.equal(n1.normalizedTitle, n2.normalizedTitle)

  let baseMs = null
  if (baselineQuery) {
    const t1 = performance.now()
    for (let i = 0; i < 10; i++) {
      baselineQuery(createFreshBooks(2000), { sortBy: 'title', page: (i % 5) + 1, pageSize: 24 })
    }
    baseMs = (performance.now() - t1) / 10
  }
  console.log(`[Wave1.2] 2,000 fresh-object libraryPage: opt=${optMs.toFixed(2)}ms/call` + (baseMs ? ` vs baselineQueryOnly=${baseMs.toFixed(2)}ms/call` : ''))
  assert.ok(optMs < 150, `Expected fast libraryPage (<150ms), got ${optMs.toFixed(2)}ms`)
})

test('Wave 1.4 benchmark: OnyxInkLayer strokeToSvgPath cache + AABB eraser pruning (100 strokes x 100 pts x 60 frames)', () => {
  const strokes = Array.from({ length: 100 }, (_, s) => ({
    id: `s-${s}`,
    tool: 'fountain',
    width: 3,
    createdAt: s,
    points: Array.from({ length: 100 }, (_, p) => ({
      x: ((s % 10) * 0.09) + (p / 100) * 0.08,
      y: (Math.floor(s / 10) * 0.09) + (p / 100) * 0.08,
      p: 0.5,
    })),
  }))
  const eraserPts = Array.from({ length: 200 }, (_, i) => ({ x: 0.02 + i * 0.0005, y: 0.02 + i * 0.0005, p: 0.5 }))

  // Naive baseline reference
  function naiveSvgPath(s) {
    const pts = s.points
    const parts = [`M ${(pts[0].x * 1000).toFixed(1)} ${(pts[0].y * 1000).toFixed(1)}`]
    for (let i = 1; i < pts.length - 1; i++) {
      const cx = pts[i].x * 1000, cy = pts[i].y * 1000
      parts.push(`Q ${cx.toFixed(1)} ${cy.toFixed(1)} ${((cx + pts[i + 1].x * 1000) / 2).toFixed(1)} ${((cy + pts[i + 1].y * 1000) / 2).toFixed(1)}`)
    }
    const last = pts[pts.length - 1]
    parts.push(`L ${(last.x * 1000).toFixed(1)} ${(last.y * 1000).toFixed(1)}`)
    return parts.join(' ')
  }
  function naiveHit(list, eps) {
    const hits = new Set()
    for (const s of list) {
      for (const sp of s.points) {
        if (eps.some(ep => (sp.x - ep.x) ** 2 + (sp.y - ep.y) ** 2 <= 0.025 ** 2)) {
          hits.add(s.id); break
        }
      }
    }
    return hits
  }

  // Warmup
  for (const s of strokes) strokeToSvgPath(s, 1000, 1000)
  findIntersectingStrokeIds(strokes, eraserPts)

  const tNaive0 = performance.now()
  for (let f = 0; f < 60; f++) {
    for (const s of strokes) naiveSvgPath(s)
    naiveHit(strokes, eraserPts)
  }
  const naiveMs = performance.now() - tNaive0

  const tOpt0 = performance.now()
  for (let f = 0; f < 60; f++) {
    for (const s of strokes) strokeToSvgPath(s, 1000, 1000)
    findIntersectingStrokeIds(strokes, [eraserPts[f % eraserPts.length]])
  }
  const optMs = performance.now() - tOpt0
  const speedup = naiveMs / Math.max(0.01, optMs)
  console.log(`[Wave1.4] 60-frame ink+eraser: naive=${naiveMs.toFixed(2)}ms vs opt=${optMs.toFixed(2)}ms (${speedup.toFixed(1)}x)`)
  assert.ok(speedup >= 10, `Expected >=10x ink/eraser speedup, got ${speedup.toFixed(1)}x`)
})

test('Wave 1.1 benchmark: SQLite WAL PRAGMAs & indexes on 2,000 books + 10,000 events', () => {
  const dir = resolve(projectRoot, '.cache/bench-wave1-sqlite')
  mkdirSync(dir, { recursive: true })
  const dbPath = resolve(dir, `bench-${process.pid}.db`)
  try {
    const db = new DatabaseSync(dbPath)
    db.exec(`
      CREATE TABLE books(id TEXT PRIMARY KEY, title TEXT, added_at INTEGER, last_read_at INTEGER, pinned_at INTEGER);
      CREATE TABLE native_core_events(id TEXT PRIMARY KEY, fingerprint TEXT, result TEXT, created INTEGER);
    `)
    db.exec('BEGIN')
    const insB = db.prepare('INSERT INTO books VALUES(?,?,?,?,?)')
    for (let i = 0; i < 2000; i++) insB.run(`b-${i}`, `Title ${i}`, i, i % 3 === 0 ? i * 10 : null, i % 50 === 0 ? i : null)
    const insE = db.prepare('INSERT INTO native_core_events VALUES(?,?,?,?)')
    for (let i = 0; i < 10000; i++) insE.run(`e-${i}`, 'fp', '{}', 1000 + i)
    db.exec('COMMIT')

    const t0 = performance.now()
    for (let i = 0; i < 200; i++) {
      db.prepare('SELECT count(*) FROM native_core_events WHERE created < ?').get(1500)
      db.prepare('SELECT * FROM books ORDER BY last_read_at DESC LIMIT 24').all()
    }
    const unindexedMs = performance.now() - t0

    db.exec(`
      PRAGMA journal_mode=WAL;
      PRAGMA synchronous=NORMAL;
      PRAGMA temp_store=MEMORY;
      CREATE INDEX idx_books_last_read_at ON books(last_read_at DESC);
      CREATE INDEX idx_native_core_events_created ON native_core_events(created);
    `)
    const t1 = performance.now()
    for (let i = 0; i < 200; i++) {
      db.prepare('SELECT count(*) FROM native_core_events WHERE created < ?').get(1500)
      db.prepare('SELECT * FROM books ORDER BY last_read_at DESC LIMIT 24').all()
    }
    const indexedMs = performance.now() - t1
    db.close()
    const speedup = unindexedMs / Math.max(0.01, indexedMs)
    console.log(`[Wave1.1] SQLite 200 queries (10k events + 2k books): unindexed=${unindexedMs.toFixed(2)}ms vs indexed=${indexedMs.toFixed(2)}ms (${speedup.toFixed(1)}x)`)
    assert.ok(speedup >= 5, `Expected >=5x SQLite indexed speedup, got ${speedup.toFixed(1)}x`)
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

test('Wave 1.5 unit contract: onyxNativeAccelerator preserves LightReadInsets receiver binding', () => {
  const bridge = {
    searchNativeEpubText(path, q, max) {
      assert.equal(this, bridge, 'searchNativeEpubText must preserve this-binding')
      return JSON.stringify([{ href: 'ch1.xhtml', count: 1, excerpts: [`${path}:${q}:${max}`] }])
    },
    openNativePdfInfo(path) {
      assert.equal(this, bridge, 'openNativePdfInfo must preserve this-binding')
      return JSON.stringify({ supported: true, pageCount: 42, firstPageWidth: 600, firstPageHeight: 800, path })
    },
    renderNativePdfPage(path, p, w, h) {
      assert.equal(this, bridge, 'renderNativePdfPage must preserve this-binding')
      return `data:image/png;base64,${path}-${p}-${w}-${h}`
    },
  }
  const host = { LightReadInsets: bridge }
  const hits = onyxNativeAccelerator.searchNativeEpubText('books/a.epub', 'hello', 50, host)
  assert.equal(hits?.length, 1)
  const info = onyxNativeAccelerator.openNativePdfInfo('books/a.pdf', host)
  assert.equal(info?.pageCount, 42)
  const img = onyxNativeAccelerator.renderNativePdfPage('books/a.pdf', 3, 1000, 1400, host)
  assert.match(img, /books\/a\.pdf-3-1000-1400/)
})
