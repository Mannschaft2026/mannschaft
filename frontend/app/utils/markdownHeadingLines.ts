import { marked, type Token, type Tokens } from 'marked'
import { htmlToPlainText } from './sanitizeHtml'

/**
 * Markdown の本文で、h1〜h3 になりうる箇所とその行番号（CMP-261227-0406）。
 * 見出しの有無・順番・id は画面に描く HTML が決める。ここは「描かれた見出しが何行目か」を引くためだけに使う。
 */
export interface HeadingSource {
  lineIndex: number
  /** 目次に出す文字（書いたままの記法） */
  text: string
  /** 描かれた見出しと突き合わせる文字（空白を除いた表示文字） */
  key: string
}

export function headingKey(renderedText: string): string {
  return renderedText.replace(/\s+/g, '')
}

function countNewlines(text: string): number {
  return text.split('\n').length - 1
}

/** HTML コメントを、行数を保ったまま取り除く。閉じていないコメントは末尾まで。 */
function blankComments(html: string): string {
  let out = ''
  let position = 0
  for (;;) {
    const open = html.indexOf('<!--', position)
    if (open < 0) return out + html.slice(position)
    const close = html.indexOf('-->', open + 4)
    const end = close < 0 ? html.length : close + 3
    out += html.slice(position, open) + '\n'.repeat(countNewlines(html.slice(open, end)))
    position = end
  }
}

export function findHeadingSources(markdown: string): HeadingSource[] {
  const source = markdown.replace(/\r\n?/g, '\n')
  const lines = source.split('\n')
  const sources: HeadingSource[] = []
  // 引用・一覧の中の見出しは字下げや `>` が外れた形で届くので、行を前から探して対応させる。
  let cursor = 0

  function findLine(raw: string): number {
    const first = raw.split('\n', 1)[0]!.trim()
    for (let i = cursor; i < lines.length; i++) {
      if (lines[i]!.includes(first)) return i
    }
    return cursor
  }

  function addRawHtmlHeadings(raw: string, startLine: number): void {
    const html = blankComments(raw)
    const opens = [...html.matchAll(/<h[1-3](?=[\s/>])/gi)]
    let line = startLine
    let counted = 0
    for (const [index, open] of opens.entries()) {
      line += countNewlines(html.slice(counted, open.index))
      counted = open.index
      const tagEnd = html.indexOf('>', open.index)
      if (tagEnd < 0) break
      const segment = html.slice(tagEnd + 1, opens[index + 1]?.index ?? html.length)
      const text = htmlToPlainText(segment).split('\n', 1)[0]!.trim()
      sources.push({ lineIndex: line, text, key: headingKey(text) })
    }
  }

  function visit(tokens: Token[]): void {
    for (const token of tokens) {
      if (token.type === 'heading') {
        const heading = token as Tokens.Heading
        cursor = findLine(heading.raw)
        if (heading.depth <= 3) {
          const template = document.createElement('template')
          template.innerHTML = marked.parser([heading])
          sources.push({
            lineIndex: cursor,
            text: heading.text.replace(/\n/g, ' ').trim(),
            key: headingKey(template.content.textContent ?? ''),
          })
        }
        cursor += 1
      } else if (token.type === 'list') {
        visit((token as Tokens.List).items)
      } else if (token.type === 'blockquote' || token.type === 'list_item') {
        visit((token as Tokens.Blockquote).tokens)
      } else if (token.type === 'html' || token.type === 'paragraph' || token.type === 'text') {
        if (/<h[1-3][\s/>]/i.test(token.raw)) addRawHtmlHeadings(token.raw, findLine(token.raw))
      }
    }
  }

  let offset = 0
  let line = 0
  for (const token of marked.lexer(source)) {
    // 行番号は本文中の位置から数える（トークンにならない部分があってもずれないように）。
    const at = source.indexOf(token.raw, offset)
    if (at >= 0) {
      line += countNewlines(source.slice(offset, at))
      cursor = Math.max(cursor, line)
      visit([token])
      line += countNewlines(token.raw)
      offset = at + token.raw.length
    } else {
      visit([token])
    }
  }
  return sources
}
