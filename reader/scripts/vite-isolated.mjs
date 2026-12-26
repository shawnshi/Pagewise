import { randomUUID } from 'node:crypto'
import { realpathSync, lstatSync } from 'node:fs'
import { createServer as createNetServer } from 'node:net'
import { dirname, isAbsolute, relative, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'

export const readerRoot = fileURLToPath(new URL('../', import.meta.url))
const workspace = resolve(readerRoot, '..')

// Resolve the existing prefix too: a not-yet-created child can traverse a junction.
function physicalPath(path) {
  const suffix = []
  let current = resolve(path)
  for (;;) {
    try { return resolve(realpathSync(current), ...suffix) } catch (error) {
      if (error.code !== 'ENOENT') throw error
      try {
        if (lstatSync(current).isSymbolicLink()) throw new Error(`Dangling path alias: ${current}`)
      } catch (statError) { if (statError.code !== 'ENOENT') throw statError }
      const parent = dirname(current)
      if (parent === current) throw error
      suffix.unshift(relative(parent, current))
      current = parent
    }
  }
}

function within(base, path) {
  const rel = relative(base, path)
  return rel === '' || (!rel.startsWith(`..${sep}`) && rel !== '..' && !isAbsolute(rel))
}

function rejectDependencies(path) {
  const absolute = resolve(path)
  const physical = physicalPath(absolute)
  if ([absolute, physical].some(value => value.split(/[\\/]/).some(part => part.toLowerCase() === 'node_modules'))
    || within(physicalPath(resolve(readerRoot, 'node_modules')), physical)) {
    throw new Error(`Vite path must not resolve into node_modules: ${path}`)
  }
  return physical
}

export function isolatedCacheDir(base = resolve(workspace, '.cache/vite'), root = readerRoot) {
  rejectDependencies(root)
  const absolute = resolve(root, base)
  const physical = rejectDependencies(absolute)
  if (!within(resolve(workspace, '.cache'), absolute)
    || !within(resolve(physicalPath(workspace), '.cache'), physical)) {
    throw new Error(`Vite cache must stay in this workspace's .cache: ${base}`)
  }
  const child = resolve(absolute, `${process.pid}-${randomUUID()}`)
  rejectDependencies(child)
  return child
}

function guardedConfig(inlineConfig) {
  const root = inlineConfig.root === undefined ? readerRoot : resolve(inlineConfig.root)
  // Validate before loading a config or allowing any cache mkdir.
  const cacheDir = isolatedCacheDir(inlineConfig.cacheDir, root)
  const server = inlineConfig.server?.port === 0 && inlineConfig.server?.strictPort === undefined
    ? { ...inlineConfig.server, strictPort: false }
    : inlineConfig.server
  return { ...inlineConfig, ...(server !== undefined ? { server } : {}), root, configLoader: 'runner', cacheDir }
}

async function allocateEphemeralPort(host = '127.0.0.1') {
  return new Promise((resolvePort, reject) => {
    const probe = createNetServer()
    probe.unref()
    probe.on('error', reject)
    probe.listen(0, host, () => {
      const addr = probe.address()
      const port = typeof addr === 'object' && addr ? addr.port : 0
      probe.close(err => (err ? reject(err) : resolvePort(port)))
    })
  })
}

export async function createServer(inlineConfig = {}) {
  let effectiveConfig = inlineConfig
  if (inlineConfig.server?.port === 0) {
    const freePort = await allocateEphemeralPort(inlineConfig.server.host || '127.0.0.1')
    effectiveConfig = {
      ...inlineConfig,
      server: { ...inlineConfig.server, port: freePort, strictPort: false },
    }
  }
  const config = guardedConfig(effectiveConfig)
  const { createServer: viteCreateServer } = await import('vite')
  const server = await viteCreateServer(config)
  if (config.configFile !== false) {
    const origListen = server.listen.bind(server)
    server.listen = async (...args) => {
      const result = await origListen(...args)
      const cap = ms => new Promise(resolve => { const t = setTimeout(resolve, ms); t.unref?.() })
      try {
        await Promise.race([
          (async () => {
            await server.environments?.client?.depsOptimizer?.init?.()
            await server.transformRequest('/src/main.ts').catch(() => {})
            await server.waitForRequestsIdle?.()
          })(),
          cap(45_000),
        ])
      } catch {
        // Best-effort warmup; individual requests will still resolve normally.
      }
      return result
    }
  }
  return server
}

export async function build(inlineConfig = {}) {
  const config = guardedConfig(inlineConfig)
  const { build: viteBuild } = await import('vite')
  return viteBuild(config)
}

export async function preview(inlineConfig = {}) {
  const config = guardedConfig(inlineConfig)
  const { preview: vitePreview } = await import('vite')
  return vitePreview(config)
}

// The retirement fixture also uses Vite's path utility, not another startup API.
export { normalizePath } from 'vite'
