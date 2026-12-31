import { marked } from 'marked'
import { applyHeadingIds } from '~/composables/useMarkdownRenderer'
import { findHeadingSources, headingKey } from '~/utils/markdownHeadingLines'
import { sanitizeHtml } from '~/utils/sanitizeHtml'

interface Heading {
  level: number
  text: string
  lineIndex: number
  id: string
}

export function useMarkdownEditor(
  modelValue: Ref<string>,
  emit: (event: 'update:modelValue', value: string) => void,
) {
  const { t } = useI18n()
  const textareaRef = ref<HTMLTextAreaElement | null>(null)
  const previewPaneRef = ref<HTMLElement | null>(null)

  // ──────────────── 描画（目次・プレビュー共通） ────────────────
  const rendered = computed(() => {
    const val = modelValue.value
    if (!val || val === '.') return { html: '', headings: [] }
    return applyHeadingIds(sanitizeHtml(marked(val) as string))
  })

  // ──────────────── 目次 ────────────────
  // 見出しの並びと id はプレビューの HTML そのもの（閲覧ページと同じ作り方）。本文からは行番号だけを引く。
  const headings = computed<Heading[]>(() => {
    if (rendered.value.headings.length === 0) return []
    const sources = findHeadingSources(modelValue.value)
    const byKey = new Map<string, { indexes: number[]; head: number }>()
    for (const [index, source] of sources.entries()) {
      const entry = byKey.get(source.key)
      if (entry) entry.indexes.push(index)
      else byKey.set(source.key, { indexes: [index], head: 0 })
    }
    let next = 0
    let lineIndex = 0
    return rendered.value.headings.map(({ id, level, text }) => {
      const entry = byKey.get(headingKey(text))
      while (entry && entry.head < entry.indexes.length && entry.indexes[entry.head]! < next) entry.head++
      const index = entry?.indexes[entry.head]
      if (index === undefined) return { id, level, text, lineIndex }
      next = index + 1
      lineIndex = sources[index]!.lineIndex
      return { id, level, text: sources[index]!.text, lineIndex }
    })
  })

  function jumpToHeading(heading: Heading, showPreview: Ref<boolean>) {
    if (showPreview.value && previewPaneRef.value) {
      const escaped = typeof CSS !== 'undefined' ? CSS.escape(heading.id) : heading.id
      const el = previewPaneRef.value.querySelector(`#${escaped}`)
      if (el) {
        el.scrollIntoView({ behavior: 'smooth', block: 'start' })
        return
      }
    }
    const el = textareaRef.value
    if (!el) return
    const lines = modelValue.value.split('\n')
    let pos = 0
    for (let i = 0; i < heading.lineIndex; i++) pos += lines[i]!.length + 1
    el.focus()
    el.setSelectionRange(pos, pos + lines[heading.lineIndex]!.length)
    const ratio = heading.lineIndex / Math.max(lines.length - 1, 1)
    el.scrollTop = ratio * el.scrollHeight
  }

  // ──────────────── 文字数・行数 ────────────────
  const charCount = computed(() => modelValue.value.replace(/^\.$/m, '').length)
  const lineCount = computed(() => (modelValue.value || '').split('\n').length)

  // ──────────────── プレビュー HTML ────────────────
  const previewHtml = computed(() => {
    const val = modelValue.value
    if (!val || val === '.') {
      return `<p class="empty-msg">${t('markdown_editor.preview.empty')}</p>`
    }
    return rendered.value.html
  })

  // ──────────────── テキスト挿入ヘルパー ────────────────
  function wrap(prefix: string, suffix: string, placeholder: string) {
    const el = textareaRef.value
    if (!el) return
    const start = el.selectionStart
    const end = el.selectionEnd
    const selected = modelValue.value.substring(start, end) || placeholder
    const newVal =
      modelValue.value.substring(0, start) +
      prefix +
      selected +
      suffix +
      modelValue.value.substring(end)
    emit('update:modelValue', newVal)
    nextTick(() => {
      el.focus()
      el.setSelectionRange(start + prefix.length, start + prefix.length + selected.length)
    })
  }

  function insertLinePrefix(prefix: string) {
    const el = textareaRef.value
    if (!el) return
    const start = el.selectionStart
    const lineStart = modelValue.value.lastIndexOf('\n', start - 1) + 1
    const newVal =
      modelValue.value.substring(0, lineStart) + prefix + modelValue.value.substring(lineStart)
    emit('update:modelValue', newVal)
    nextTick(() => {
      el.focus()
      const pos = start + prefix.length
      el.setSelectionRange(pos, pos)
    })
  }

  function insertBlock(template: string) {
    const el = textareaRef.value
    if (!el) return
    const start = el.selectionStart
    const before = modelValue.value.substring(0, start)
    const after = modelValue.value.substring(start)
    const sep = before.endsWith('\n') || before === '' ? '' : '\n'
    const newVal = before + sep + template + after
    emit('update:modelValue', newVal)
    nextTick(() => {
      el.focus()
      const pos = start + sep.length + template.length
      el.setSelectionRange(pos, pos)
    })
  }

  // ──────────────── 目次ブロック挿入 ────────────────
  function insertTocBlock() {
    if (hasTocBlock.value) return
    const items = headings.value
    const summary = `<details>\n<summary>${t('markdown_editor.toc.title')}</summary>\n\n`
    let block: string

    if (items.length === 0) {
      block = `${summary}- ${t('markdown_editor.sample.toc_empty')}\n\n</details>\n`
    } else {
      const lines = items
        .map((h) => {
          const indent = '  '.repeat(h.level - 1)
          return `${indent}- [${h.text}](#${h.id})`
        })
        .join('\n')
      block = `${summary}${lines}\n\n</details>\n`
    }

    insertBlock(block)
  }

  // ──────────────── 目次ブロック → 見出し生成 ────────────────
  const hasTocBlock = computed(() => /<details>/i.test(modelValue.value))

  function generateHeadingsFromToc() {
    const content = modelValue.value
    const detailsMatch = /<details>([\s\S]*?)<\/details>/i.exec(content)
    if (!detailsMatch) return

    const detailsEnd = detailsMatch.index + detailsMatch[0].length

    interface Section {
      headingLine: string
      key: string
      body: string
    }

    const tocItems: { level: number; text: string }[] = []
    for (const line of detailsMatch[1]!.split('\n')) {
      const m = line.match(/^(\s*)-\s+(.+)$/)
      if (!m) continue
      const text = m[2]!.replace(/\[([^\]]+)\]\([^)]*\)/g, '$1').trim()
      const level = Math.min(Math.floor(m[1]!.length / 2) + 1, 3)
      if (text) tocItems.push({ level, text })
    }
    if (tocItems.length === 0) return

    const afterDetails = content.substring(detailsEnd).replace(/^\n+/, '')
    const existingSections: Section[] = []
    const headingRe = /^(#{1,3} .+)$/gm
    let prev: { line: string; key: string; end: number } | null = null
    let m: RegExpExecArray | null

    while ((m = headingRe.exec(afterDetails)) !== null) {
      if (prev) {
        existingSections.push({
          headingLine: prev.line,
          key: prev.key,
          body: afterDetails.slice(prev.end, m.index),
        })
      }
      prev = { line: m[1]!, key: m[1]!.replace(/^#+\s+/, '').toLowerCase(), end: m.index + m[0].length }
    }
    if (prev) {
      existingSections.push({
        headingLine: prev.line,
        key: prev.key,
        body: afterDetails.slice(prev.end),
      })
    }

    const used = new Set<number>()
    const rebuilt = tocItems.map(({ level, text }) => {
      const heading = '#'.repeat(level) + ' ' + text
      const idx = existingSections.findIndex((s, i) => !used.has(i) && s.key === text.toLowerCase())
      let body = '\n'
      if (idx >= 0) {
        used.add(idx)
        body = existingSections[idx]!.body.trim() ? existingSections[idx]!.body : '\n'
      }
      return heading + '\n' + body.replace(/^\n/, '')
    })

    const orphanSections = existingSections.filter(
      (_, i) => !used.has(i) && existingSections[i]!.body.trim(),
    )
    const orphans =
      orphanSections.length > 0
        ? [
            `---\n\n**── ${t('markdown_editor.sample.removed')} ──**\n\n> ${t('markdown_editor.sample.removed_note')}\n`,
            ...orphanSections.map((s) => s.headingLine + '\n' + s.body.replace(/^\n/, '')),
          ]
        : []

    const newDoc = [...rebuilt, ...orphans]
      .join('\n')
      .replace(/\n{3,}/g, '\n\n')
      .trimEnd()

    emit('update:modelValue', content.substring(0, detailsEnd) + '\n\n' + newDoc + '\n')
    nextTick(() => textareaRef.value?.focus())
  }

  // ──────────────── キーボードショートカット ────────────────
  function onKeydown(e: KeyboardEvent) {
    if ((e.ctrlKey || e.metaKey) && e.key === 'b') {
      e.preventDefault()
      wrap('**', '**', t('markdown_editor.sample.bold_text'))
    } else if ((e.ctrlKey || e.metaKey) && e.key === 'i') {
      e.preventDefault()
      wrap('*', '*', t('markdown_editor.sample.italic_text'))
    }
  }

  return {
    textareaRef,
    previewPaneRef,
    headings,
    jumpToHeading,
    charCount,
    lineCount,
    previewHtml,
    wrap,
    insertLinePrefix,
    insertBlock,
    insertTocBlock,
    hasTocBlock,
    generateHeadingsFromToc,
    onKeydown,
  }
}
