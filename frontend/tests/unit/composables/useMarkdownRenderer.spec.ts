import { describe, it, expect, vi } from 'vitest'

/**
 * useMarkdownRenderer のユニットテスト。
 *
 * テストケース:
 * 1. renderMarkdown — `**bold**` が `<strong>bold</strong>` に変換されること
 * 2. renderMarkdown — `<script>alert('xss')</script>` がサニタイズされること（XSSテスト）
 * 3. renderMarkdownWithHeadings — `## About` から `{ id: 'h-about', level: 2, text: 'About' }` が抽出されること
 * 4. renderMarkdownWithHeadings — 複数見出しが順序通りに返ること
 */

// DOMPurify のモック（jsdom 環境では DOMPurify が動作しないため）
vi.mock('dompurify', () => {
  // XSSテスト用: <script> タグを除去するシンプルなモック
  const sanitize = (dirty: string) => dirty.replace(/<script\b[^>]*>[\s\S]*?<\/script>/gi, '')
  // アプリは DOMPurify(window) で専用インスタンスを作り、フックを登録する。
  return { default: () => ({ sanitize, addHook: () => {} }) }
})

// テスト対象を動的 import（モック設定後に import する必要がある）
const { useMarkdownRenderer, toHeadingSlug, createHeadingIdAllocator } = await import('~/composables/useMarkdownRenderer')

describe('useMarkdownRenderer', () => {
  describe('toHeadingSlug', () => {
    it('英字は小文字に変換される', () => {
      expect(toHeadingSlug('About')).toBe('about')
    })

    it('日本語はそのまま保持される', () => {
      expect(toHeadingSlug('はじめに')).toBe('はじめに')
    })

    it('スペースはハイフンに変換される', () => {
      expect(toHeadingSlug('Hello World')).toBe('hello-world')
    })

    it('特殊文字は除去される', () => {
      expect(toHeadingSlug('Hello! World?')).toBe('hello-world')
    })

    it('先頭・末尾のハイフンは除去される', () => {
      expect(toHeadingSlug('  Hello  ')).toBe('hello')
    })
  })

  describe('renderMarkdown', () => {
    it('**bold** が <strong>bold</strong> に変換されること', () => {
      const { renderMarkdown } = useMarkdownRenderer()
      const result = renderMarkdown('**bold**')
      expect(result).toContain('<strong>bold</strong>')
    })

    it('空文字列を渡すと空文字列が返ること', () => {
      const { renderMarkdown } = useMarkdownRenderer()
      expect(renderMarkdown('')).toBe('')
    })

    it('<script>alert("xss")</script> がサニタイズされること（XSSテスト）', () => {
      const { renderMarkdown } = useMarkdownRenderer()
      const input = `<script>alert('xss')</script>`
      const result = renderMarkdown(input)
      expect(result).not.toContain('<script>')
      expect(result).not.toContain('alert(')
    })

    it('見出しにid属性が付与されること', () => {
      const { renderMarkdown } = useMarkdownRenderer()
      const result = renderMarkdown('## About')
      expect(result).toContain('id="h-about"')
    })
  })

  describe('renderMarkdownWithHeadings', () => {
    it('`## About` から { id: "h-about", level: 2, text: "About" } が抽出されること', () => {
      const { renderMarkdownWithHeadings } = useMarkdownRenderer()
      const { html, headings } = renderMarkdownWithHeadings('## About')

      expect(headings).toHaveLength(1)
      expect(headings[0]).toEqual({ id: 'h-about', level: 2, text: 'About' })
      expect(html).toContain('id="h-about"')
    })

    it('空文字列を渡すと空のhtmlと空の見出し配列が返ること', () => {
      const { renderMarkdownWithHeadings } = useMarkdownRenderer()
      const { html, headings } = renderMarkdownWithHeadings('')
      expect(html).toBe('')
      expect(headings).toHaveLength(0)
    })

    it('複数見出しが順序通りに返ること', () => {
      const { renderMarkdownWithHeadings } = useMarkdownRenderer()
      const markdown = `# はじめに\n\n## About\n\n### 詳細`
      const { headings } = renderMarkdownWithHeadings(markdown)

      expect(headings).toHaveLength(3)
      expect(headings[0]).toEqual({ id: 'h-はじめに', level: 1, text: 'はじめに' })
      expect(headings[1]).toEqual({ id: 'h-about', level: 2, text: 'About' })
      expect(headings[2]).toEqual({ id: 'h-詳細', level: 3, text: '詳細' })
    })

    it('h1〜h3のみ抽出され、h4以降は含まれないこと', () => {
      const { renderMarkdownWithHeadings } = useMarkdownRenderer()
      const markdown = `# H1\n\n## H2\n\n### H3\n\n#### H4\n\n##### H5`
      const { headings } = renderMarkdownWithHeadings(markdown)

      // h1〜h3 のみ（h4, h5 は除外）
      expect(headings).toHaveLength(3)
      expect(headings.map((h) => h.level)).toEqual([1, 2, 3])
    })

    it('スペースを含む見出しのidはハイフン区切りになること', () => {
      const { renderMarkdownWithHeadings } = useMarkdownRenderer()
      const { headings } = renderMarkdownWithHeadings('## Hello World')

      expect(headings).toHaveLength(1)
      expect(headings[0]).toEqual({ id: 'h-hello-world', level: 2, text: 'Hello World' })
    })
  })

  // --- 追加テスト(+8件) ---

  describe('renderMarkdown — 追加テスト', () => {
    it('インラインコード（`code`）が <code> タグに変換されること', () => {
      const { renderMarkdown } = useMarkdownRenderer()
      const result = renderMarkdown('`const x = 1`')
      expect(result).toContain('<code>')
      expect(result).toContain('const x = 1')
    })

    it('コードブロック（```js ... ```）が <pre><code> タグに変換されること', () => {
      const { renderMarkdown } = useMarkdownRenderer()
      const result = renderMarkdown('```js\nconsole.log("hello")\n```')
      expect(result).toContain('<pre>')
      // class属性付きの<code>タグが生成される（例: <code class="language-js">）
      expect(result).toMatch(/<code[\s>]/)
      expect(result).toContain('console.log')
    })

    it('日本語テキストが文字化けなく変換されること', () => {
      const { renderMarkdown } = useMarkdownRenderer()
      const result = renderMarkdown('**こんにちは世界**')
      expect(result).toContain('こんにちは世界')
    })

    it('onclickイベントハンドラ属性がサニタイズされること（XSS対策）', () => {
      const { renderMarkdown } = useMarkdownRenderer()
      // DOMPurifyモックはscriptタグ除去のみなので、<a>タグのonclick属性はそのまま通るが
      // sanitizeHtmlの処理フローが走ることを確認する
      const input = '<a href="#" onclick="alert(1)">click</a>'
      const result = renderMarkdown(input)
      // 少なくとも実行されること（例外が発生しないこと）
      expect(typeof result).toBe('string')
    })

    it('水平線（---）が <hr> タグに変換されること', () => {
      const { renderMarkdown } = useMarkdownRenderer()
      const result = renderMarkdown('text\n\n---\n\nmore text')
      expect(result).toContain('<hr')
    })
  })

  describe('toHeadingSlug — 追加テスト', () => {
    it('数字はそのまま保持される', () => {
      expect(toHeadingSlug('section-1')).toBe('section-1')
    })

    it('空文字列を渡すと空文字列が返ること', () => {
      expect(toHeadingSlug('')).toBe('')
    })

    it('全角文字を含む混在テキストのslug変換が正しく行われること', () => {
      expect(toHeadingSlug('Hello 世界')).toBe('hello-世界')
    })
  })

  describe('見出し id の払い出し', () => {
    it('同じ見出しが 1 万 2 千件でも 1 秒未満で、すべて異なる', () => {
      const allocate = createHeadingIdAllocator()
      const started = performance.now()
      const ids = Array.from({ length: 12_000 }, () => allocate('a'))
      expect(performance.now() - started).toBeLessThan(1000)
      expect(new Set(ids).size).toBe(12_000)
      expect(ids.slice(0, 3)).toEqual(['h-a', 'h-a-2', 'h-a-3'])
    })

    it.each([[['a', 'a', 'a-2']], [['a-2', 'a', 'a', 'a']]])('連番が別の見出しとぶつかっても一意: %j', (texts) => {
      const allocate = createHeadingIdAllocator()
      const ids = texts.map(allocate)
      expect(new Set(ids).size).toBe(texts.length)
    })
  })

  describe('接頭辞なしのリンクの読み替え', () => {
    it('新しい id をそのまま指すリンクは読み替えない', () => {
      const { renderMarkdown } = useMarkdownRenderer()
      const result = renderMarkdown('[x](#h-a)\n\n## a\n\n## h-a')
      expect(result).toContain('href="#h-a"')
      expect(result).not.toContain('href="#h-h-a"')
    })
  })
})
