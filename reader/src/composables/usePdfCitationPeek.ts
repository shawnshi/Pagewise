/**
 * In-page PDF citation / internal-link peek card state (D4).
 * Shows target page excerpt before jumping away from the current page.
 */
import { ref } from 'vue'

export interface PdfCitationPeekState {
  destPage: number
  destY: number
  label: string
  excerpt: string
  loading: boolean
}

export function usePdfCitationPeek(loadPageText: (page: number) => Promise<string>) {
  const activePeek = ref<PdfCitationPeekState | null>(null)
  let seq = 0

  function closePeek() {
    seq++
    activePeek.value = null
  }

  async function openPeek(destPage: number, destY = 0, label = '') {
    const token = ++seq
    activePeek.value = {
      destPage,
      destY,
      label: label.trim() || `第 ${destPage} 页`,
      excerpt: '',
      loading: true,
    }
    try {
      const text = await loadPageText(destPage)
      if (token !== seq) return
      activePeek.value = {
        destPage,
        destY,
        label: label.trim() || `第 ${destPage} 页`,
        excerpt: text.replace(/\s+/g, ' ').trim().slice(0, 320),
        loading: false,
      }
    } catch {
      if (token !== seq) return
      activePeek.value = {
        destPage,
        destY,
        label: label.trim() || `第 ${destPage} 页`,
        excerpt: '',
        loading: false,
      }
    }
  }

  return {
    activePeek,
    openPeek,
    closePeek,
  }
}
