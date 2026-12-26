/**
 * Dynamic zero-keyboard contextual intent chips (R1-S3).
 * Returns exactly 3 single-tap prompts tailored to document format, category, language & selection state.
 */

export interface ContextChipInput {
  format?: string | null
  category?: string | null
  language?: 'zh' | 'en'
  hasSelection?: boolean
}

export interface ContextIntentChip {
  id: string
  label: string
  prompt: string
}

const CLASSIC_RE = /古籍|文学|哲学|历史|经史|classical|literature|philosophy|history|poetry|guji/i
const TECH_RE = /医学|计算机|技术|工程|经济|金融|论文|科学|medical|clinical|cs|tech|science|paper|journal|economics/i

export function buildContextualIntentChips(input: ContextChipInput): [ContextIntentChip, ContextIntentChip, ContextIntentChip] {
  const lang = input.language === 'en' ? 'en' : 'zh'
  const fmt = (input.format || '').toLowerCase()
  const cat = (input.category || '').trim()
  const isPdf = fmt === 'pdf'
  const isClassic = CLASSIC_RE.test(cat)
  const isTech = TECH_RE.test(cat)

  if (input.hasSelection) {
    if (lang === 'en') {
      return [
        { id: 'explain', label: 'Explain excerpt', prompt: 'Explain this excerpt clearly, distinguishing textual evidence from background.' },
        { id: 'verify', label: 'Check assumptions', prompt: 'List the key claim and implicit assumptions in this excerpt.' },
        { id: 'card', label: 'Make study card', prompt: 'Turn this excerpt into a concise Q&A study card.' },
      ]
    }
    return [
      { id: 'explain', label: '解读选文', prompt: '解读当前选文：说明核心含义与背景，严格区分原文依据与背景补充。' },
      { id: 'verify', label: '拆解假设', prompt: '提炼这段话的核心主张，并列出其隐含前提或边界条件。' },
      { id: 'card', label: '转复习卡', prompt: '将这段选文提炼为一张简洁的问答式复习卡片（含问题与精炼答案）。' },
    ]
  }

  if (isClassic) {
    if (lang === 'en') {
      return [
        { id: 'paraphrase', label: 'Plain paraphrase', prompt: 'Provide a clear modern paraphrase of the supplied passage.' },
        { id: 'allusion', label: 'Allusions & refs', prompt: 'Explain key allusions, names, or historical references in this passage.' },
        { id: 'syntax', label: 'Structure analysis', prompt: 'Analyze the rhetorical structure and key terms of this passage.' },
      ]
    }
    return [
      { id: 'paraphrase', label: '白话今译', prompt: '将当前原文忠实译为现代白话，不随意增删原文含义。' },
      { id: 'allusion', label: '典故考据', prompt: '解释本段中的人物、地名、典故与专有名词，注明不确定处。' },
      { id: 'syntax', label: '句法拆解', prompt: '拆解本段的句法结构、论证层次与关键用词。' },
    ]
  }

  if (isPdf || isTech) {
    if (lang === 'en') {
      return [
        { id: 'methods', label: 'Methods & data', prompt: 'Break down the methods, key data, and findings shown on this page.' },
        { id: 'concepts', label: 'Core concepts', prompt: 'List and define the core technical concepts or terms on this page.' },
        { id: 'card', label: 'Anki Q&A card', prompt: 'Draft concise Q&A flashcards covering the key takeaways on this page.' },
      ]
    }
    return [
      { id: 'methods', label: '拆解方法与数据', prompt: '拆解本页提及的研究方法、关键数据与结论边界。' },
      { id: 'concepts', label: '核查核心概念', prompt: '提取本页关键术语与中英对照概念，并给出简明释义。' },
      { id: 'card', label: '转 Anki 卡片', prompt: '基于本页核心要点生成 2–3 条简洁的问答式复习卡片。' },
    ]
  }

  if (lang === 'en') {
    return [
      { id: 'summary', label: 'Summarize page', prompt: 'Summarize the main points of the supplied reading passage.' },
      { id: 'logic', label: 'Argument flow', prompt: 'Outline the argument flow and key claims in this passage.' },
      { id: 'concepts', label: 'Key terms', prompt: 'Explain the important terms or references appearing in this passage.' },
    ]
  }
  return [
    { id: 'summary', label: '总结本页要点', prompt: '总结当前页面的核心要点与结论。' },
    { id: 'logic', label: '梳理论证脉络', prompt: '梳理本段文字的论证逻辑、关键论据与转折关系。' },
    { id: 'concepts', label: '拆解核心概念', prompt: '提取并解释本页中出现的重要概念、术语或人物。' },
  ]
}
