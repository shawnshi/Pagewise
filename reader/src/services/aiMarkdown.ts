import { marked } from 'marked'

const ALLOWED_TAGS = new Set([
  'p',
  'br',
  'strong',
  'b',
  'em',
  'i',
  'code',
  'pre',
  'ul',
  'ol',
  'li',
  'blockquote',
  'h1',
  'h2',
  'h3',
  'h4',
  'hr',
  'table',
  'thead',
  'tbody',
  'tr',
  'th',
  'td',
  'a',
])

const VOID_TAGS = new Set(['br', 'hr'])

const STRIP_BLOCK_RE =
  /<(script|style|iframe|object|embed|svg|math|form|textarea|select)\b[^>]*>[\s\S]*?<\/\1\s*>|<(?:script|style|iframe|object|embed|svg|math|form|textarea|select|img|input|meta|link|base)\b[^>]*\/?>|<!--[\s\S]*?-->/gi

function escapeAttr(value: string): string {
  return value
    .replaceAll('&', '&amp;')
    .replaceAll('"', '&quot;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
}

function extractSafeHttpHref(attrs: string): string | null {
  const match = /\bhref\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))/i.exec(attrs)
  if (!match) return null
  const raw = (match[1] ?? match[2] ?? match[3] ?? '').trim()
  // Reject whitespace/control characters used to obfuscate javascript:/data: schemes.
  const normalized = raw.replace(/[\u0000-\u0020\u007f]/g, '')
  if (!/^https?:\/\//i.test(normalized)) return null
  return escapeAttr(raw)
}

export function sanitizeAiHtml(html: string): string {
  if (!html) return ''
  let withoutDangerous = html
  for (let i = 0; i < 5; i++) {
    const next = withoutDangerous.replace(STRIP_BLOCK_RE, '')
    if (next === withoutDangerous) break
    withoutDangerous = next
  }
  return withoutDangerous.replace(/<(\/?)([a-zA-Z0-9-]+)([^>]*)>/g, (_full, slash: string, rawTag: string, attrs: string) => {
    const tag = rawTag.toLowerCase()
    if (!ALLOWED_TAGS.has(tag)) return ''
    if (slash) {
      return VOID_TAGS.has(tag) ? '' : `</${tag}>`
    }
    if (tag === 'a') {
      const safeHref = extractSafeHttpHref(attrs)
      return safeHref ? `<a href="${safeHref}" target="_blank" rel="noopener noreferrer">` : '<a>'
    }
    return `<${tag}>`
  })
}

export function renderAiMarkdown(source: string): string {
  if (!source || !source.trim()) return ''
  const rawHtml = marked.parse(source, { breaks: true, gfm: true, async: false }) as string
  return sanitizeAiHtml(rawHtml)
}
