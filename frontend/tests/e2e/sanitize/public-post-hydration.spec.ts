import { createRequire } from 'node:module'
import { test, expect } from '@playwright/test'
import type { Component } from 'vue'
import { bundlePublicPostDetail } from '../../helpers/publicPostDetailBundle'

/**
 * CMP-261227-0406 試練: 公開記事の本文を、サーバーの HTML から実 Chromium で hydrate する（AC-7・AC-8）。
 *
 * 単体の PublicPostDetail.ssr.spec.ts は happy-dom なので、実 DOMPurify で装飾が残ることと、
 * ブラウザの HTML 解析を通した後の hydration mismatch は判定できない。その 2 点をここで見る。
 * Nuxt dev サーバー・ログイン・API には依存しない。
 */

test.use({ storageState: { cookies: [], origins: [] } })

const require = createRequire(import.meta.url)
let browserCode = ''
let render: (post: Record<string, unknown>) => Promise<string>

test.beforeAll(async () => {
  const { createSSRApp, h } = require('vue') as typeof import('vue')
  const { renderToString } = require('vue/server-renderer') as typeof import('vue/server-renderer')
  const module = { exports: {} as { PublicPostDetail: Component } }
  new Function('require', 'module', 'exports', await bundlePublicPostDetail('server'))(require, module, module.exports)
  render = (post) => {
    const instance = createSSRApp({ render: () => h(module.exports.PublicPostDetail, { post }) })
    instance.component('PublicAuthorIdentityBadge', { render: () => h('span', '投稿者') })
    return renderToString(instance)
  }
  browserCode = await bundlePublicPostDetail('browser')
})

const BODY = '\n<h2>見出し</h2>\n<p style="text-align:center;position:fixed"><strong>太字</strong>の文<br>1 &lt; 2 &amp; 3&nbsp;</p>'
  + '<table><tbody><tr><td align="right">値</td></tr></tbody></table>'
  + '<div class="fixed" style="position:fixed;inset:0">覆い</div><script>window.__xss=1</script >'
  + '<img src=x onerror=window.__xss=1><iframe srcdoc="<script>parent.__xss=1</script>"></iframe>\n'

for (const scopeType of ['TEAM', 'ORGANIZATION'] as const) {
  test(`AC-7/8: ${scopeType} の公開記事は、サーバーの HTML の時点で無害で、mismatch なく装飾付きへ切り替わる`, async ({ page }) => {
    const post = {
      sourceType: 'BLOG_POST', sourceId: 1, title: '公開記事の題', bodyHtml: BODY, author: { displayName: '投稿者' },
      scope: { type: scopeType, id: 1, name: '名前' }, publishedAt: '2026-12-01T00:00:00Z',
    }
    const warnings: string[] = []
    page.on('console', (message) => {
      if (message.type() === 'warning' || message.type() === 'error') warnings.push(message.text())
    })
    page.on('pageerror', error => warnings.push(String(error)))
    await page.route('**/*', route => route.abort())

    await page.setContent(`<!doctype html><html><body><style>.fixed{position:fixed}</style><div id="app">${await render(post)}</div></body></html>`)
    const body = page.getByTestId('public-post-body')
    await expect(body).toHaveCount(1)
    expect(await body.locator('*').count()).toBe(0)
    await expect(body).toContainText('太字の文')
    await expect(body).toContainText('1 < 2 & 3')
    expect(await page.evaluate(() => Reflect.get(window, '__xss'))).toBeUndefined()

    await page.addScriptTag({ content: `${browserCode};window.__publicPost = __publicPost` })
    await page.evaluate(p => (Reflect.get(window, '__publicPost') as { mount: (post: unknown) => void }).mount(p), post)
    await expect(body).toHaveAttribute('data-sanitized', 'true')
    await expect(body).toHaveCount(1)
    await expect(body.locator('h2')).toHaveText('見出し')
    await expect(body.locator('strong')).toHaveText('太字')
    await expect(body.locator('td')).toHaveAttribute('align', 'right')
    await expect(body.locator('p')).toHaveCSS('text-align', 'center')
    expect(await body.locator('*').evaluateAll(els => els.filter(el => getComputedStyle(el).position !== 'static').length)).toBe(0)
    await expect(body.locator('script, iframe, [onerror], [class]')).toHaveCount(0)
    expect(await page.evaluate(() => Reflect.get(window, '__xss'))).toBeUndefined()
    expect(warnings.filter(text => /hydration|mismatch|vue warn|error:/i.test(text))).toEqual([])
  })
}
