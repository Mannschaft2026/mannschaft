// @vitest-environment happy-dom
import { createRequire } from 'node:module'
import type { Component } from 'vue'
import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest'
import { bundlePublicPostDetail } from '../../../helpers/publicPostDetailBundle'

/**
 * CMP-261227-0406 試練: 公開記事のサーバー描画と、ブラウザでの切り替え（AC-7・AC-8・AC-11）。
 *
 * Vitest の Nuxt 環境は import.meta.server を false に焼き込むので、部品の import ではサーバーの分岐を通れない。
 * そこで実物の PublicPostDetail.vue と sanitizeHtml.ts を Vite でサーバー用・ブラウザ用に別々にビルドし、
 * 前者を vue/server-renderer で描き、その HTML を後者で hydrate する（Nuxt の本番と同じ二段構え）。
 *
 * happy-dom では実 DOMPurify の消毒の正しさは判定できない。ここでは「サーバー出力にタグが無いこと」と
 * 「mount 後に sanitizeHtml の結果へ切り替わること」だけを見て、装飾が残ることは tests/e2e/sanitize/ が実 Chromium で見る。
 */

const require = createRequire(import.meta.url)
const { createSSRApp, h, nextTick } = require('vue') as typeof import('vue')
const { renderToString } = require('vue/server-renderer') as typeof import('vue/server-renderer')

interface Bundle {
  PublicPostDetail: Component
  sanitizeHtml: (dirty: string | null | undefined, options?: { allowSvg?: boolean }) => string
  htmlToPlainText: (html: string | null | undefined) => string
}

async function bundle(isServer: boolean): Promise<Bundle> {
  const code = await bundlePublicPostDetail(isServer ? 'server' : 'client')
  const module = { exports: {} as Bundle }
  // サーバーには DOM が無い。window / document を隠し、触れたら落ちるようにする。
  const dom = isServer ? [undefined, undefined] : [window, document]
  new Function('require', 'module', 'exports', 'window', 'document', code)(require, module, module.exports, ...dom)
  return module.exports
}

let server: Bundle
let client: Bundle
beforeAll(async () => {
  server = await bundle(true)
  client = await bundle(false)
})

type BodyHtml = string | null | undefined

function appFor(source: Bundle, bodyHtml: BodyHtml, scopeType: 'TEAM' | 'ORGANIZATION' = 'TEAM') {
  const post = {
    sourceType: 'BLOG_POST',
    sourceId: 1,
    title: '公開記事の題',
    bodyHtml,
    author: { displayName: '投稿者' },
    scope: { type: scopeType, id: 1, name: '名前' },
    publishedAt: '2026-12-01T00:00:00Z',
  }
  const instance = createSSRApp({ render: () => h(source.PublicPostDetail, { post }) })
  instance.component('PublicAuthorIdentityBadge', { render: () => h('span', '投稿者') })
  return instance
}

function tagsOf(html: string): string[] {
  return html.match(/<\/?[a-z!][^>]*>/gi) ?? []
}

const mounted: { unmount: () => void }[] = []
afterEach(() => {
  mounted.splice(0).forEach(instance => instance.unmount())
  document.body.innerHTML = ''
  vi.restoreAllMocks()
})

/** サーバーの HTML を置いて hydrate する。mount 直後（onMounted の再描画より前）の DOM の写しも返す。 */
async function hydrate(bodyHtml: BodyHtml) {
  const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
  const error = vi.spyOn(console, 'error').mockImplementation(() => {})
  const root = document.createElement('div')
  root.innerHTML = await renderToString(appFor(server, bodyHtml))
  document.body.append(root)
  const instance = appFor(client, bodyHtml)
  instance.mount(root)
  mounted.push(instance)
  const first = root.innerHTML
  await nextTick()
  await nextTick()
  const messages = [...warn.mock.calls, ...error.mock.calls].map(call => String(call[0]))
  return { root, first, messages }
}

const ATTACKS: [string, string][] = [
  ['閉じタグに空白のある script', '<p>本文</p><script>window.__xss=1</script >'],
  ['引用符なしの onerror', '<p>本文</p><img src=x onerror=window.__xss=1>'],
  ['スラッシュ区切りの onerror', '<p>本文</p><img/src=x/onerror=window.__xss=1>'],
  ['閉じない script', '<p>本文</p><script>window.__xss=1'],
  ['iframe', '<p>本文</p><iframe src="https://evil.example/"></iframe>'],
  ['srcdoc の iframe', '<p>本文</p><iframe srcdoc="<script>parent.__xss=1</script>"></iframe>'],
  ['style 要素', '<p>本文</p><style>body{display:none}</style>'],
  ['svg の onload', '<p>本文</p><svg/onload=window.__xss=1>'],
  ['form と password', '<p>本文</p><form action="https://evil.example/"><input type="password"></form>'],
  ['Nuxt の id', '<p>本文</p><div id="__NUXT_DATA__" class="fixed inset-0">偽</div>'],
  ['入れ子で復元される script', '<p>本文</p><scr<script></script>ipt>window.__xss=1</scr<script></script>ipt>'],
  ['実体参照で書いたタグ', '<p>本文</p>&lt;img src=x onerror=window.__xss=1&gt;'],
  ['正当な装飾', '<h2>見出し</h2><p><strong>本文</strong></p><ul><li>項目</li></ul>'],
]

describe('AC-7: 公開記事のサーバー出力', () => {
  for (const scopeType of ['TEAM', 'ORGANIZATION'] as const) {
    it.each(ATTACKS)(`${scopeType} の記事: %s から来たタグが 1 つも無く、文は読める`, async (_, bodyHtml) => {
      const html = await renderToString(appFor(server, bodyHtml, scopeType))
      const plain = await renderToString(appFor(server, '無害', scopeType))
      expect(tagsOf(html)).toEqual(tagsOf(plain))
      expect(html).toContain('本文')
      expect(html.match(/data-testid="public-post-body"/g)).toHaveLength(1)
      expect(html).not.toContain('data-sanitized')
    })
  }

  it('本文の改行を保つ', async () => {
    const html = await renderToString(appFor(server, '<p>一行目</p><p>二行目<br>三行目</p>'))
    expect(html).toMatch(/一行目\s*\n\s*二行目\s*\n\s*三行目/)
    // 改行を文字のまま出すので、CSS で折り返しを保つ指定が要る。
    expect(html).toMatch(/<[^>]*(?:whitespace-pre|white-space:\s*pre)[^>]*data-testid="public-post-body"|<[^>]*data-testid="public-post-body"[^>]*(?:whitespace-pre|white-space:\s*pre)/)
  })
})

describe('AC-8: mount 後の切り替え', () => {
  it('hydration 直後は文字だけで、mount 後に消毒済みの v-html へ切り替わる', async () => {
    const bodyHtml = '<h2>見出し</h2><p><strong>太字</strong>の文</p>'
    const { root, first } = await hydrate(bodyHtml)
    const before = document.createElement('div')
    before.innerHTML = first
    const initial = before.querySelectorAll('[data-testid="public-post-body"]')
    expect(initial).toHaveLength(1)
    expect(initial[0]!.children).toHaveLength(0)
    expect(initial[0]!.textContent).toContain('太字の文')
    expect(initial[0]!.hasAttribute('data-sanitized')).toBe(false)

    const bodies = root.querySelectorAll('[data-testid="public-post-body"]')
    expect(bodies).toHaveLength(1)
    expect(bodies[0]!.getAttribute('data-sanitized')).toBe('true')
    const expected = document.createElement('div')
    expected.innerHTML = client.sanitizeHtml(bodyHtml)
    expect(expected.children.length).toBeGreaterThan(0)
    expect(bodies[0]!.innerHTML).toBe(expected.innerHTML)
  })

  it.each([
    ['装飾のある本文', '<h2>見出し</h2><p>一行目<br>二行目</p><ul><li>項目</li></ul>'],
    ['改行・空白で始まり終わる本文', '\n\n  <p>本文</p>\n<p>続き</p>\n\n'],
    ['実体参照のある本文', '<p>1 &lt; 2 &amp;&amp; &quot;引用&quot;&nbsp;&#39;文&#39;</p>'],
    ['ブラウザが直す壊れた HTML', '<p>甲<table><p>乙</table><div>丙</p>'],
    ['攻撃の本文', '<p>本文</p><script>window.__xss=1</script ><img src=x onerror=window.__xss=1>'],
  ])('hydration mismatch を出さない: %s', async (_, bodyHtml) => {
    const { messages } = await hydrate(bodyHtml)
    expect(messages.filter(message => /hydration|mismatch/i.test(message))).toEqual([])
  })
})

describe('AC-11: 空の本文', () => {
  it.each([[null], [undefined], [''], ['.']])('bodyHtml=%j でもサーバー描画と hydrate が落ちない', async (bodyHtml) => {
    const { root, messages } = await hydrate(bodyHtml)
    const bodies = root.querySelectorAll('[data-testid="public-post-body"]')
    expect(bodies).toHaveLength(1)
    expect(bodies[0]!.textContent!.trim()).toBe(bodyHtml === '.' ? '.' : '')
    expect(messages).toEqual([])
  })
})

describe('sanitizeHtml（サーバー）', () => {
  it.each([
    [null], [undefined], [''], ['.'], ['ただの文'], ['<p>正当</p>'], ['<script>window.__xss=1</script >'], ['<img src=x onerror=window.__xss=1>'],
  ])('%j に必ず空文字を返す', (dirty) => {
    expect(server.sanitizeHtml(dirty)).toBe('')
    expect(server.sanitizeHtml(dirty, { allowSvg: true })).toBe('')
  })
})

describe('htmlToPlainText', () => {
  /** サーバーとブラウザで同じ結果になることも、毎回確かめる。 */
  function plain(html: string | null | undefined): string {
    const result = server.htmlToPlainText(html)
    expect(client.htmlToPlainText(html)).toBe(result)
    return result
  }

  it.each([[null, ''], [undefined, ''], ['', ''], ['.', '.'], ['ただの文', 'ただの文']])('%j は %j になる', (html, expected) => {
    expect(plain(html)).toBe(expected)
  })

  it('段落・改行・見出し・項目の区切りを改行にする', () => {
    const lines = plain('<h2>題</h2><p>一行目</p><p>二行目<br>三行目<br/>四行目</p><ul><li>甲</li><li>乙</li></ul>').split('\n')
    expect(lines.map(line => line.trim()).filter(Boolean)).toEqual(['題', '一行目', '二行目', '三行目', '四行目', '甲', '乙'])
  })

  it('文中の装飾のタグは、文を区切らずに取り除く', () => {
    expect(plain('<p>これは<strong>太字</strong>の<a href="https://example.com/">リンク</a>です</p>').trim()).toBe('これは太字のリンクです')
  })

  it.each([
    ['<p>前</p><script>window.__xss=1</script><p>後</p>'],
    ['<p>前</p><SCRIPT type="module">window.__xss=1</SCRIPT ><p>後</p>'],
    ['<p>前</p><style>.__xss{color:red}</style><p>後</p>'],
  ])('script・style を中身ごと落とす: %s', (html) => {
    const text = plain(html)
    expect(text).not.toContain('__xss')
    expect(text).toContain('前')
    expect(text).toContain('後')
  })

  it('文字参照を 1 回だけ戻す（補間で見える文字が元の本文と同じになる）', () => {
    expect(plain('<p>1 &lt; 2 &amp;&amp; &quot;a&quot; &#39;b&#39; &#x3042; &amp;lt;</p>').trim()).toBe('1 < 2 && "a" \'b\' あ &lt;')
  })

  it.each(['<script', '<script>', '<style>', '<!--', '<', '<p ', '&#', '</'])('閉じない %j が続く長い本文でも、サーバーを止めない', (unit) => {
    const started = performance.now()
    server.htmlToPlainText(unit.repeat(50_000))
    expect(performance.now() - started).toBeLessThan(1000)
  })

  it('片割れのサロゲートは U+FFFD にする（サーバーの出力とブラウザの DOM を食い違わせない）', () => {
    expect(plain('<p>a\uD800b\uDC00c𠮷</p>')).toBe('a\uFFFDb\uFFFDc𠮷')
  })

  it.each(['&#x110000;', '&#99999999;', '&#xD800;', '&#0;', '&unknown;'])('範囲外の文字参照 %s で落ちない', (html) => {
    expect(() => plain(html)).not.toThrow()
  })
})
