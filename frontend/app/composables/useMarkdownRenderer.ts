import { marked } from 'marked'
import { sanitizeHtml } from '~/utils/sanitizeHtml'

/**
 * 見出し情報（TOC生成用）
 */
export interface Heading {
  /** 見出しに付けた id（例: "はじめに" → "h-はじめに"、"About" → "h-about"） */
  id: string
  /** 見出しレベル（1〜6） */
  level: number
  /** 見出しテキスト */
  text: string
}

/**
 * 見出しテキストをID（slug）に変換する。
 * - 英数字は小文字に変換
 * - 日本語文字はそのまま保持
 * - スペースはハイフンに変換
 * - それ以外の特殊文字は除去
 * - 先頭・末尾のハイフンは除去
 */
export function toHeadingSlug(text: string): string {
  return text
    .toLowerCase()
    .replace(/\s+/g, '-')
    .replace(/[^\w\u3040-\u9fff-]/g, '')
    .replace(/^-+|-+$/g, '')
}

/**
 * 見出しの id を順に払い出す関数を作る。編集画面の目次・プレビュー・閲覧ページはすべてこれを使う。
 * 固定の接頭辞 `h-` で、アプリ側の id（`__NUXT_DATA__` 等）との衝突を避ける。
 * 同じ見出しが続くときは `-2`, `-3` を足して、それぞれを指せるようにする。
 */
export function createHeadingIdAllocator(): (text: string) => string {
  const used = new Set<string>()
  // 同じ見出しが大量に続いても、毎回 -2 から探し直さないように、次の番号を覚えておく。
  const nextNumber = new Map<string, number>()
  return (text: string) => {
    const base = 'h-' + text
      .trim()
      .replace(/[^\w\u3040-\u9fff]+/g, '-')
      .toLowerCase()
      .replace(/^-|-$/g, '')
    let id = base
    if (used.has(id)) {
      let n = nextNumber.get(base) ?? 2
      // 連番が別の見出し（`a-2` など）と重なる場合は、次の番号へ進む。
      do id = `${base}-${n++}`
      while (used.has(id))
      nextNumber.set(base, n)
    }
    used.add(id)
    return id
  }
}

/**
 * **消毒済みの** HTML の h1〜h3 に id を付け、TOC 用の見出し一覧とともに返す。
 * id は消毒で全部落ちるので、必ず消毒の後に呼ぶこと。
 *
 * 本文に書かれた接頭辞なしの見出しリンク（`#まとめ`）は、該当する見出しがあれば新しい id へ読み替える。
 */
export function applyHeadingIds(cleanHtml: string): { html: string; headings: Heading[] } {
  if (!cleanHtml) return { html: '', headings: [] }

  // template の中身は非活性なので、画像の取得などは起きない。
  const template = document.createElement('template')
  template.innerHTML = cleanHtml
  const headings: Heading[] = []
  const legacyTargets = new Map<string, string>()
  const currentTargets = new Set<string>()
  const allocate = createHeadingIdAllocator()

  for (const element of template.content.querySelectorAll('h1, h2, h3')) {
    const text = (element.textContent ?? '').trim()
    const id = allocate(text)
    element.setAttribute('id', id)
    headings.push({ id, level: Number(element.localName.slice(1)), text })
    currentTargets.add(`#${id}`).add(`#${encodeURI(id)}`)

    const legacy = toHeadingSlug(element.innerHTML.replace(/<[^>]+>/g, ''))
    if (!legacy) continue
    // marked はリンク先を URL エンコードするので、両方の書き方を受ける。
    for (const href of [`#${legacy}`, `#${encodeURI(legacy)}`]) {
      if (!legacyTargets.has(href)) legacyTargets.set(href, `#${id}`)
    }
  }
  if (headings.length === 0) return { html: cleanHtml, headings }

  for (const link of template.content.querySelectorAll('a[href^="#"]')) {
    const href = link.getAttribute('href')!
    // すでに新しい id を指しているリンクは、そのままにする。
    const target = currentTargets.has(href) ? undefined : legacyTargets.get(href)
    if (target) link.setAttribute('href', target)
  }

  return { html: template.innerHTML, headings }
}

/**
 * Markdown文字列のレンダリングユーティリティ。
 * - `renderMarkdown`: XSS対策済みHTML文字列に変換
 * - `renderMarkdownWithHeadings`: HTML + TOC用見出しリストに変換
 */
export function useMarkdownRenderer() {
  /**
   * Markdown文字列をサニタイズ済みHTML文字列に変換する。
   * h1〜h3見出しにはid属性が付与される。
   */
  function renderMarkdown(markdown: string): string {
    return renderMarkdownWithHeadings(markdown).html
  }

  /**
   * Markdown文字列をHTML + 見出しリストに変換する（TOC生成用）。
   * 返却されるhtmlはサニタイズ済み。
   * 各見出しには id属性が付与される（例: `<h2 id="h-about">About</h2>`）。
   */
  function renderMarkdownWithHeadings(markdown: string): { html: string; headings: Heading[] } {
    if (!markdown) return { html: '', headings: [] }
    return applyHeadingIds(sanitizeHtml(marked(markdown) as string))
  }

  return { renderMarkdown, renderMarkdownWithHeadings }
}
