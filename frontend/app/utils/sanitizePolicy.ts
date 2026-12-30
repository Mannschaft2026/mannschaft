/**
 * {@link ~/utils/sanitizeHtml} の許可表（CMP-261227-0406）。純粋なデータと純粋関数だけを置き、DOM には触れない。
 *
 * ここに無い要素・属性・style の値・URL のスキームは、すべて落とす。
 */

export const HTML_TAGS: string[] = [
  'p', 'br', 'hr', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'ul', 'ol', 'li', 'a', 'strong', 'b', 'em', 'i', 'u', 's', 'del',
  'ins', 'sub', 'sup', 'mark', 'small', 'code', 'pre', 'kbd', 'blockquote', 'q', 'span', 'div', 'table', 'thead', 'tbody',
  'tfoot', 'tr', 'th', 'td', 'caption', 'colgroup', 'col', 'img', 'figure', 'figcaption', 'details', 'summary', 'dl', 'dt',
  'dd', 'video', 'source', 'audio', 'font', 'center', 'input',
]

/** 要素ごとに許す属性。`style` はここに無くてもinput 以外の全要素で（値を検査したうえで）許す。 */
const HTML_ATTRIBUTES_BY_TAG: Record<string, string[]> = {
  a: ['href', 'title'],
  img: ['src', 'alt', 'title', 'width', 'height'],
  video: ['src', 'controls', 'poster', 'preload', 'width', 'height'],
  audio: ['src', 'controls', 'preload', 'width', 'height'],
  source: ['src', 'type'],
  code: ['class'],
  th: ['align', 'colspan', 'rowspan'],
  td: ['align', 'colspan', 'rowspan'],
  ol: ['start'],
  font: ['color'],
  details: ['open'],
  input: ['type', 'checked', 'disabled'],
}

export const HTML_ATTRIBUTES: string[] = [...new Set(['style', ...Object.values(HTML_ATTRIBUTES_BY_TAG).flat()])]

/** 印影（BE の SealGenerator の出力）に使うものだけ。 */
export const SVG_TAGS: string[] = ['svg', 'circle', 'text']

export const SVG_ATTRIBUTES: string[] = [
  'xmlns', 'width', 'height', 'viewBox', 'cx', 'cy', 'r', 'fill', 'stroke', 'stroke-width', 'opacity', 'x', 'y',
  'text-anchor', 'dy', 'font-size', 'font-family', 'font-weight',
]

const SVG_ATTRIBUTE_SET = new Set(SVG_ATTRIBUTES.map(name => name.toLowerCase()))

const COLOR = /^(?:[a-z]+|#(?:[0-9a-f]{3}|[0-9a-f]{4}|[0-9a-f]{6}|[0-9a-f]{8})|(?:rgb|hsl)a?\([\d.,%\s/]+\))$/i
const DECORATION = /^(?:none|underline|line-through|overline)$/i

const STYLE_RULES: Record<string, RegExp> = {
  'color': COLOR,
  'background-color': COLOR,
  'text-align': /^(?:left|center|right|justify|start|end)$/i,
  'font-weight': /^(?:normal|bold|bolder|lighter|[1-9]00)$/i,
  'font-style': /^(?:normal|italic|oblique)$/i,
  'text-decoration': DECORATION,
  'text-decoration-line': DECORATION,
}

/** 性質と値が完全に一致した宣言だけを残して組み立て直す。残らなければ空文字。 */
export function filterStyle(style: string): string {
  const kept: string[] = []
  for (const declaration of style.split(';')) {
    const colon = declaration.indexOf(':')
    if (colon < 0) continue
    const property = declaration.slice(0, colon).trim().toLowerCase()
    let value = declaration.slice(colon + 1).trim()
    const bang = value.lastIndexOf('!')
    if (bang >= 0 && value.slice(bang + 1).trim().toLowerCase() === 'important') value = value.slice(0, bang).trim()
    if (Object.hasOwn(STYLE_RULES, property) && STYLE_RULES[property]!.test(value)) kept.push(`${property}: ${value}`)
  }
  return kept.join('; ')
}

/**
 * URL のスキームが許可されたものか。スキームの無いもの（相対・`#`・`//host`）は許す。
 * ブラウザは URL 中のタブ・改行や前後の制御文字を取り除いて解釈するので、空白と制御文字を除いてから判定する。
 */
export function isAllowedUrl(url: string, allowContact: boolean): boolean {
  // eslint-disable-next-line no-control-regex -- 制御文字を挟んだスキームを見逃さないために除去する
  const compact = url.replace(/[\u0000-\u0020\u007F-\u00A0\u1680\u180E\u2000-\u2029\u205F\u3000\uFEFF]/g, '')
  const scheme = /^([a-z][a-z0-9+.-]*):/i.exec(compact)?.[1]?.toLowerCase()
  if (!scheme) return true
  return scheme === 'http' || scheme === 'https' || (allowContact && (scheme === 'mailto' || scheme === 'tel'))
}

/** HTML の要素の属性値を検査する。残す値を返し、落とすなら null。 */
export function filterHtmlAttribute(tag: string, name: string, value: string): string | null {
  // checkbox は type / checked / disabled 以外を持たせない（style も含む）。
  if (name === 'style') return tag === 'input' ? null : filterStyle(value) || null
  if (!Object.hasOwn(HTML_ATTRIBUTES_BY_TAG, tag) || !HTML_ATTRIBUTES_BY_TAG[tag]!.includes(name)) return null
  switch (name) {
    case 'href':
      return isAllowedUrl(value, true) ? value : null
    case 'src':
    case 'poster':
      return isAllowedUrl(value, false) ? value : null
    case 'class':
      return /^language-[\w+#.-]+$/.test(value) ? value : null
    case 'width':
    case 'height':
    case 'start':
      return /^\d+$/.test(value) ? value : null
    case 'colspan':
    case 'rowspan':
      return /^\d+$/.test(value) && Number(value) >= 1 && Number(value) <= 100 ? value : null
    default:
      return value
  }
}

/** SVG の要素の属性値を検査する。`url(...)`（CSS エスケープで書いたものを含む）は外部参照になるので落とす。 */
export function filterSvgAttribute(name: string, value: string): string | null {
  if (!SVG_ATTRIBUTE_SET.has(name)) return null
  return /url\s*\(|\\/i.test(value) ? null : value
}
