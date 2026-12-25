/**
 * Cross-file & same-file EPUB footnote/endnote resolver (D4).
 * Resolves `epub:type~="noteref"` / `[role="doc-noteref"]` / `#fn*` / `#note*` / `#endnote*`
 * without navigating away from the active reading position.
 */
import { ref } from 'vue'

export interface EpubFootnoteState {
  href: string
  label: string
  text: string
  loading: boolean
}

const FOOTNOTE_HREF_RE = /#(?:fn|note|endnote|footnote|ftn|ref|en)[-_a-z0-9]*/i

export function isFootnoteHref(href: string, el?: Element | null): boolean {
  if (el) {
    const epubType = el.getAttribute('epub:type') || el.getAttribute('type') || ''
    const role = el.getAttribute('role') || ''
    if (/\bnoteref\b/i.test(epubType) || role === 'doc-noteref') return true
    if (el.closest('sup') && href.includes('#')) return true
  }
  return FOOTNOTE_HREF_RE.test(href)
}

export function useEpubFootnotes() {
  const activeFootnote = ref<EpubFootnoteState | null>(null)

  function closeFootnote() {
    activeFootnote.value = null
  }

  async function resolveFootnote(
    view: { book?: { resolveHref?: (href: string) => { index: number; anchor?: (doc: Document) => Element | Range | null } | null; sections?: Array<{ createDocument?: () => Promise<Document> }> } } | null,
    href: string,
    label = '',
  ): Promise<boolean> {
    if (!view?.book?.resolveHref || !href.includes('#')) return false
    const resolved = view.book.resolveHref(href)
    if (!resolved || typeof resolved.index !== 'number') return false
    const section = view.book.sections?.[resolved.index]
    if (!section?.createDocument) return false

    activeFootnote.value = { href, label: label.trim() || '注释', text: '', loading: true }
    try {
      const doc = await section.createDocument()
      const fragId = href.slice(href.indexOf('#') + 1)
      let target: Element | Range | null = resolved.anchor ? resolved.anchor(doc) : null
      if (!target && fragId) {
        try { target = doc.getElementById(decodeURIComponent(fragId)) } catch { target = doc.getElementById(fragId) }
      }
      if (!target) {
        activeFootnote.value = null
        return false
      }
      const rawText = target instanceof Element
        ? (target.textContent ?? '')
        : target.toString()
      const cleaned = rawText.replace(/\s+/g, ' ').replace(/^[↩↑←\s]+|[↩↑←\s]+$/g, '').trim()
      if (!cleaned) {
        activeFootnote.value = null
        return false
      }
      activeFootnote.value = {
        href,
        label: label.trim() || '注释',
        text: cleaned.slice(0, 1200),
        loading: false,
      }
      return true
    } catch {
      activeFootnote.value = null
      return false
    }
  }

  return {
    activeFootnote,
    isFootnoteHref,
    resolveFootnote,
    closeFootnote,
  }
}
