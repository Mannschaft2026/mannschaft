import DOMPurify from 'dompurify'
import {
  HTML_ATTRIBUTES,
  HTML_TAGS,
  SVG_ATTRIBUTES,
  SVG_TAGS,
  filterHtmlAttribute,
  filterSvgAttribute,
} from './sanitizePolicy'

const SVG_NAMESPACE = 'http://www.w3.org/2000/svg'

let instance: ReturnType<typeof DOMPurify> | undefined

/** 消毒専用の DOMPurify。フックは生成時に1回だけ登録し、アプリ内の既定インスタンスは汚さない。 */
function purifier(): ReturnType<typeof DOMPurify> {
  if (instance) return instance
  const purify = DOMPurify(window)

  purify.addHook('uponSanitizeElement', (node, data) => {
    // 残すのは Markdown のチェックリストの checkbox だけ。
    if (data.tagName === 'input' && (node as Element).getAttribute('type')?.toLowerCase() !== 'checkbox') {
      node.parentNode?.removeChild(node)
    }
  })

  purify.addHook('uponSanitizeAttribute', (element, data) => {
    const value = element.namespaceURI === SVG_NAMESPACE
      ? filterSvgAttribute(data.attrName, data.attrValue)
      : filterHtmlAttribute(element.localName, data.attrName, data.attrValue)
    if (value === null) data.keepAttr = false
    else data.attrValue = value
  })

  // `is` 属性だけは `is=""`（空の値）が残る。DOMPurify が空で付け直すためで、ここで消すと、
  // ブラウザが要素の生成時に覚えた元の値を直列化で書き戻してしまう。空の値は何の効果も持たない。
  purify.addHook('afterSanitizeAttributes', (element) => {
    if (element.localName === 'input') element.setAttribute('disabled', '')
  })

  instance = purify
  return purify
}

/**
 * v-html に渡す HTML 文字列を、許可表（{@link ./sanitizePolicy}）に沿って消毒する。
 * SVG（印影）は allowSvg を指定したときだけ、svg / circle / text に限って通す。
 *
 * サーバー（SSR）には DOM が無く安全に消毒できないので、必ず空文字を返す。
 * サーバーで本文を読める形にするには {@link htmlToPlainText} を `{{ }}` で出すこと。
 */
export function sanitizeHtml(dirty: string | null | undefined, options?: { allowSvg?: boolean }): string {
  if (import.meta.server || !dirty) return ''
  return purifier().sanitize(dirty, {
    ALLOWED_TAGS: options?.allowSvg ? [...SVG_TAGS, '#text'] : HTML_TAGS,
    ALLOWED_ATTR: options?.allowSvg ? SVG_ATTRIBUTES : HTML_ATTRIBUTES,
    ALLOW_DATA_ATTR: false,
    ALLOW_ARIA_ATTR: false,
  })
}

// ── 素の文字列化（DOM を使わないので、サーバーでもブラウザでも同じ結果になる） ──

/** 前後で改行する要素。 */
const BLOCK_TAGS = new Set([
  'p', 'div', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'ul', 'ol', 'li', 'dl', 'dt', 'dd', 'table', 'caption', 'tr',
  'blockquote', 'pre', 'hr', 'figure', 'figcaption', 'details', 'summary', 'center',
])

/** 中身ごと落とす要素と、その閉じタグを探す式。 */
const RAW_TEXT_END: Record<string, RegExp> = {
  script: /<\/script(?=[\s/>])/gi,
  style: /<\/style(?=[\s/>])/gi,
}

const NAMED_ENTITIES: Record<string, string> = {
  amp: '&', lt: '<', gt: '>', quot: '"', apos: '\'', nbsp: '\u00A0', copy: '©', reg: '®', trade: '™',
  hellip: '…', mdash: '—', ndash: '–', lsquo: '‘', rsquo: '’', ldquo: '“', rdquo: '”', times: '×', yen: '¥',
}

function decodeEntity(match: string, body: string): string {
  if (body.startsWith('#')) {
    const hex = body[1] === 'x' || body[1] === 'X'
    const code = Number.parseInt(body.slice(hex ? 2 : 1), hex ? 16 : 10)
    const valid = code > 0 && code <= 0x10FFFF && (code < 0xD800 || code > 0xDFFF)
    return valid ? String.fromCodePoint(code) : '\uFFFD'
  }
  return Object.hasOwn(NAMED_ENTITIES, body) ? NAMED_ENTITIES[body]! : match
}

function decodeEntities(text: string): string {
  return text.replace(/&(#[xX][0-9a-fA-F]+|#\d+|[a-zA-Z][a-zA-Z0-9]*);/g, decodeEntity)
}

/** `<` の位置から始まるタグの `>` を、引用符の中を飛ばして探す。閉じていなければ -1。 */
function findTagEnd(html: string, start: number): number {
  let quote = ''
  let afterEquals = false
  for (let i = start + 1; i < html.length; i++) {
    const char = html[i]!
    if (quote) {
      if (char === quote) quote = ''
    } else if (char === '>') {
      return i
    } else if (afterEquals && (char === '"' || char === '\'')) {
      quote = char
      afterEquals = false
    } else if (char === '=') {
      afterEquals = true
    } else if (!/\s/.test(char)) {
      afterEquals = false
    }
  }
  return -1
}

/**
 * HTML を「読める素の文字列」にする。
 *
 * **出力は安全な HTML ではない。必ず `{{ }}` で補間し、v-html に渡さないこと。**
 * 利用者の書いた長い本文で SSR が止まらないよう、入力の長さに対して線形の時間で走る。
 */
export function htmlToPlainText(html: string | null | undefined): string {
  if (!html) return ''
  let out = ''
  let position = 0
  while (position < html.length) {
    const open = html.indexOf('<', position)
    if (open < 0) {
      out += decodeEntities(html.slice(position))
      break
    }
    out += decodeEntities(html.slice(position, open))
    if (html.startsWith('<!--', open)) {
      const end = html.indexOf('-->', open + 4)
      if (end < 0) break
      position = end + 3
      continue
    }
    // タグの始まりでない `<` は、ブラウザと同じく文字として扱う。
    if (!/[a-zA-Z/!?]/.test(html[open + 1] ?? '')) {
      out += '<'
      position = open + 1
      continue
    }
    const end = findTagEnd(html, open)
    // 閉じていないタグは、以降をすべて落とす（ブラウザもタグとして飲み込む）。
    if (end < 0) break
    position = end + 1

    const closing = html[open + 1] === '/'
    let nameEnd = open + (closing ? 2 : 1)
    while (nameEnd < end && /[a-zA-Z0-9-]/.test(html[nameEnd]!)) nameEnd++
    const name: string = html.slice(open + (closing ? 2 : 1), nameEnd).toLowerCase()

    if (!closing && Object.hasOwn(RAW_TEXT_END, name)) {
      const closer: RegExp = RAW_TEXT_END[name]!
      closer.lastIndex = position
      const found = closer.exec(html)
      if (!found) break
      const closerEnd = findTagEnd(html, found.index)
      if (closerEnd < 0) break
      position = closerEnd + 1
    } else if (name === 'br' || BLOCK_TAGS.has(name)) {
      out += '\n'
    } else if (closing && (name === 'td' || name === 'th')) {
      out += ' '
    }
  }
  // 改行コードと NUL はブラウザの HTML 解析で変わるので、先にそろえて hydration の不一致を防ぐ。
  // 片割れのサロゲートも、サーバーの出力では U+FFFD になる。
  return out.replace(/\p{Surrogate}/gu, '\uFFFD').replace(/\r\n?/g, '\n').replaceAll('\u0000', '').replace(/\n{3,}/g, '\n\n').trim()
}
