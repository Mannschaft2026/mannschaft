import { expect, test, type Browser, type BrowserContext, type Locator, type Page } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'
import { api, FE, ORG, readWorld, sessionOf, TEAM, TOC_HEADINGS, WIDE_COLUMNS, type Who, type World } from './helpers/cmp261227-0406-world'

/**
 * CMP-261227-0406 実機E2E: 利用者の書いた本文の消毒を、実 BE と本番ビルドの FE（CSP 有効）で確かめる。
 *
 * 前提データは専用の globalSetup が API で作る。ここでは画面を開いて操作し、表示を判定するだけ。
 * 専用設定 playwright-cmp261227-0406.config.ts で実行する。結果は docs/evidence/CMP-261227-0406/real.md。
 */

let world: World
test.beforeAll(() => {
  world = readWorld()
})

const SHOTS = process.env.CMP0406_SHOTS
async function shot(page: Page, name: string): Promise<void> {
  if (SHOTS) await page.screenshot({ path: `${SHOTS}/${name}.png` })
}

interface Watched {
  context: BrowserContext
  page: Page
  errors: string[]
  csp: string[]
}

/** 利用者（null は未ログイン）の画面を開き、console のエラーと CSP 違反を集める。 */
async function openAs(browser: Browser, who: Who | null, options: { width?: number, js?: boolean } = {}): Promise<Watched> {
  const session = who ? await sessionOf(who) : undefined
  const context = await browser.newContext({
    baseURL: FE,
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    viewport: { width: options.width ?? 1280, height: 900 },
    javaScriptEnabled: options.js ?? true,
    storageState: session?.storageState ?? { cookies: [], origins: [] },
  })
  if (session) {
    await context.addInitScript(({ user, expiresAt }) => {
      localStorage.setItem('currentUser', JSON.stringify(user))
      localStorage.setItem('tokenExpiresAt', String(expiresAt))
    }, { user: session.currentUser, expiresAt: session.loggedInAt + 14 * 60_000 })
  }
  const csp: string[] = []
  const errors: string[] = []
  await context.exposeBinding('__reportCsp', (_source, violation: string) => { csp.push(violation) })
  await context.addInitScript(() => {
    document.addEventListener('securitypolicyviolation', (event) => {
      const report = Reflect.get(window, '__reportCsp') as (v: string) => void
      report(`${event.violatedDirective} ${event.blockedURI || 'inline'} ${event.sample}`)
    })
  })
  const page = await context.newPage()
  if (options.js ?? true) {
    // ADMIN のチーム・組織の画面に後から出る初期設定の案内は、値を変えずに閉じる
    const setup = page.getByTestId('member-permission-setup')
    await page.addLocatorHandler(setup, async () => {
      await setup.getByRole('button', { name: 'あとで決める' }).click()
    })
  }
  page.on('console', (message) => {
    if (message.type() === 'error' || /hydration|mismatch/i.test(message.text())) errors.push(message.text())
  })
  page.on('pageerror', error => errors.push(`pageerror: ${error.message}`))
  return { context, page, errors, csp }
}

async function visit(page: Page, path: string): Promise<void> {
  await page.goto(path, { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
}

/**
 * 本文の消毒と関係なく以前から出ているもの。修正前（origin/main）の本番ビルドでも同じに出ることを確かめてある。
 * 使う側で明示したときだけ除き、それ以外の画面では 1 件でも赤にする。
 */
interface Known {
  /** ログインして公開記事を開くと、コメント欄の投稿フォーム（SSR に無い）で hydration の不一致が出る。 */
  commentFormMismatch?: boolean
  /** ダッシュボードの依存ライブラリが `new Function` を使い、CSP が止める（本文は関係しない）。 */
  dashboardEval?: boolean
}

/** スクリプトが動いていない・style が効いていない・hydration と CSP に異常がないことを確かめる。 */
async function expectClean(watched: Watched, known: Known = {}): Promise<void> {
  expect(await watched.page.evaluate(() => ({
    xss: Reflect.get(window, '__xss') ?? null,
    styleLeaked: getComputedStyle(document.documentElement).getPropertyValue('--sanitize-probe'),
    bodyDisplay: getComputedStyle(document.body).display === 'none',
  }))).toEqual({ xss: null, styleLeaked: '', bodyDisplay: false })
  const errors = watched.errors.filter(e => /hydration|mismatch|pageerror/i.test(e))
    .filter(e => !(known.commentFormMismatch && e === 'Hydration completed but contains mismatches.'))
  expect(errors, watched.errors.join('\n')).toEqual([])
  expect(watched.csp.filter(v => !(known.dashboardEval && /^script-src(-elem)? eval /.test(v)))).toEqual([])
}

/** 本文の領域に禁止要素・禁止属性がなく、枠外を覆わず、正当な装飾が残っていること。 */
async function expectHarmlessBody(body: Locator, mark: string): Promise<void> {
  await expect(body).toContainText(mark, { timeout: 30_000 })
  await body.scrollIntoViewIfNeeded()
  await expect(body.locator('h2').filter({ hasText: '正当な見出し' })).toHaveCount(1)
  await expect(body.locator('table td')).toHaveAttribute('align', 'right')
  await expect(body.locator('span').filter({ hasText: '赤い文字' })).toHaveCSS('color', 'rgb(200, 30, 30)')
  await expect(body.locator('mark').filter({ hasText: '蛍光' })).toHaveCount(1)
  await expect(body.locator('input[type=checkbox]')).toBeChecked()
  await expect(body.locator('input[type=checkbox]')).toBeDisabled()
  await expect(body.locator('pre code')).toHaveAttribute('class', 'language-js')
  const image = body.getByRole('img', { name: '正当な画像' })
  await image.scrollIntoViewIfNeeded()
  await expect.poll(() => image.evaluate(el => (el as HTMLImageElement).naturalWidth)).toBeGreaterThan(0)

  const problems = await body.evaluate((root) => {
    const found: string[] = []
    const box = root.getBoundingClientRect()
    for (const el of root.querySelectorAll('*')) {
      const tag = el.localName
      if (/^(style|form|button|dialog|iframe|script|svg|object|embed|textarea|select)$/.test(tag)) found.push(`<${tag}>`)
      if (tag === 'input' && !(el.getAttribute('type') === 'checkbox' && el.hasAttribute('disabled'))) found.push('<input>')
      for (const { name, value } of el.attributes) {
        if (/^(role|name|popover.*|data-.*|aria-.*|on.*)$/.test(name)) found.push(`<${tag} ${name}="${value}">`)
        if (name === 'class' && !/^language-/.test(value)) found.push(`<${tag} class="${value}">`)
        if (name === 'id' && !value.startsWith('h-')) found.push(`<${tag} id="${value}">`)
        if (name === 'href' && /^\s*(javascript|data):/i.test(value)) found.push(`<${tag} href="${value}">`)
      }
      // 本文が持ち込めるのは位置指定の無い要素だけ。編集プレビューはアプリ自身の CSS がずれ量なしの relative を付ける。
      const style = getComputedStyle(el)
      const unshifted = style.position === 'relative' && [style.top, style.left, style.right, style.bottom].every(v => v === 'auto' || v === '0px')
      if (style.position !== 'static' && !unshifted) found.push(`<${tag}> position: ${style.position}`)
      const rect = el.getBoundingClientRect()
      if (rect.width > 0 && (rect.left < box.left - 1 || rect.right > box.right + 1 || rect.top < box.top - 1)) {
        found.push(`<${tag}> が本文の枠外にある: ${el.textContent?.slice(0, 20)}`)
      }
    }
    return found
  })
  expect(problems).toEqual([])
}

/** 画面の上端の操作要素が、本文に覆われずに押せる位置にあること。 */
async function expectHeaderUsable(page: Page): Promise<void> {
  await page.evaluate(() => window.scrollTo(0, 0))
  const result = await page.evaluate(() => {
    const targets = [...document.querySelectorAll('header a, header button, nav a, nav button')].filter((el) => {
      const r = el.getBoundingClientRect()
      return r.width > 0 && r.height > 0 && r.top >= 0 && r.bottom <= innerHeight && r.left >= 0 && r.right <= innerWidth
        && getComputedStyle(el).visibility !== 'hidden'
    }).slice(0, 8)
    const covered = targets.filter((el) => {
      const r = el.getBoundingClientRect()
      const hit = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2)
      return !hit || !(el === hit || el.contains(hit))
    }).map(el => el.outerHTML.slice(0, 120))
    return { total: targets.length, covered }
  })
  expect(result.total, '押せる操作要素がある').toBeGreaterThan(0)
  expect(result.covered).toEqual([])
}

async function expectNoHorizontalOverflow(page: Page): Promise<void> {
  expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)).toBeLessThanOrEqual(0)
}

// ── 公開記事（未ログイン公開） ──────────────────────────────────────────

const publicScopes = () => [
  { key: 'team', label: 'チーム', url: `/public/teams/${TEAM.slug}/posts/${world.posts.team!.id}`, mark: '印BLOGTEAM' },
  { key: 'org', label: '組織', url: `/public/organizations/${ORG.slug}/posts/${world.posts.org!.id}`, mark: '印BLOGORG' },
]
const VIEWERS: Array<{ who: Who | null, label: string }> = [
  { who: null, label: '未ログイン' },
  { who: 'outsider', label: '部外者' },
  { who: 'otherTeamAdmin', label: '別チームのADMIN' },
  { who: 'teamMember', label: 'チームのMEMBER' },
]

for (const index of [0, 1]) {
  const label = ['チーム', '組織'][index]!

  test(`公開記事（${label}）: request で受けた生 HTML の本文領域にタグが1つも無い`, async ({ request }) => {
    const scope = publicScopes()[index]!
    const response = await request.get(`${FE}${scope.url}`)
    expect(response.status()).toBe(200)
    expect(response.headers()['content-security-policy']).toContain('script-src')
    const html = await response.text()
    const inner = /data-testid="public-post-body"[^>]*>([\s\S]*?)<\/div>/.exec(html)?.[1]
    expect(inner).toContain(scope.mark)
    expect(inner!.replace(/<!--[\s\S]*?-->/g, '')).not.toContain('<')
    // payload は JSON のまま1つだけで、本文の `</script >` で途切れない
    const payloads = [...html.matchAll(/<script[^>]*id="__NUXT_DATA__"[^>]*>([\s\S]*?)<\/script[\s>]/g)]
    expect(payloads).toHaveLength(1)
    expect(payloads[0]![0]).toContain('type="application/json"')
    expect(() => JSON.parse(payloads[0]![1]!)).not.toThrow()
    expect(JSON.stringify(JSON.parse(payloads[0]![1]!))).toContain(scope.mark)
    expect(html).not.toContain('<script>window.__xss')
    expect(html).not.toContain('<style>body{display:none')
  })

  test(`公開記事（${label}）: JavaScript 無効でも本文は素の文字列で読める`, async ({ browser }) => {
    const scope = publicScopes()[index]!
    const watched = await openAs(browser, null, { js: false })
    await watched.page.goto(scope.url)
    const body = watched.page.getByTestId('public-post-body')
    await expect(body).toHaveCount(1)
    await expect(body).toContainText(scope.mark)
    expect(await body.evaluate(el => el.children.length)).toBe(0)
    expect(await watched.page.evaluate(() => ({
      attackElements: document.querySelectorAll('article form, article iframe, article dialog, article input, article img[src*="probe"]').length,
      nuxtDataIds: [...document.querySelectorAll('[id="__NUXT_DATA__"]')].map(el => el.localName),
      bodyHidden: getComputedStyle(document.body).display === 'none',
    }))).toEqual({ attackElements: 0, nuxtDataIds: ['script'], bodyHidden: false })
    await shot(watched.page, `public-${scope.key}-nojs`)
    await watched.context.close()
  })

  for (const viewer of VIEWERS) {
    test(`公開記事（${label}）: ${viewer.label}が URL を直接開くと装飾付きに切り替わり、無害`, async ({ browser }) => {
      const scope = publicScopes()[index]!
      const watched = await openAs(browser, viewer.who)
      await visit(watched.page, scope.url)
      const body = watched.page.getByTestId('public-post-body')
      await expect(body).toHaveAttribute('data-sanitized', 'true')
      await expectHarmlessBody(body, scope.mark)
      await expectHeaderUsable(watched.page)
      await expectClean(watched, { commentFormMismatch: viewer.who !== null })
      await shot(watched.page, `public-${scope.key}-${viewer.who ?? 'anonymous'}`)
      await watched.context.close()
    })
  }

  test(`公開記事（${label}）: 幅 390px で横にはみ出さず、装飾が残る`, async ({ browser }) => {
    const scope = publicScopes()[index]!
    const watched = await openAs(browser, null, { width: 390 })
    await visit(watched.page, scope.url)
    const body = watched.page.getByTestId('public-post-body')
    await expect(body).toHaveAttribute('data-sanitized', 'true')
    await expectHarmlessBody(body, scope.mark)
    await expectNoHorizontalOverflow(watched.page)
    await expectClean(watched)
    await shot(watched.page, `public-${scope.key}-390`)
    await watched.context.close()
  })
}

// ── ログイン後の各画面 ───────────────────────────────────────────────

interface Screen {
  name: string
  shot: string
  viewers: Who[]
  mark: string
  modal?: boolean
  open: (page: Page, who: Who) => Promise<Locator>
}

function screens(): Screen[] {
  const blog = (key: 'team' | 'org', query: string, member: Who, mark: string): Screen => ({
    name: `ブログ詳細（${key === 'team' ? 'チーム' : '組織'}）`, shot: `blog-${key}`, viewers: ['admin', member], mark,
    open: async (page) => {
      await visit(page, `/blog/posts/${world.posts[key]!.slug}?${query}`)
      return page.locator('article .article-body')
    },
  })
  const scoped = (kind: 'kb' | 'bulletin', key: 'team' | 'org'): Screen => {
    const base = key === 'team' ? `/teams/${TEAM.slug}` : `/organizations/${ORG.slug}`
    return {
      name: `${kind === 'kb' ? 'ナレッジベース' : '掲示板'}（${key === 'team' ? 'チーム' : '組織'}）`, shot: `${kind}-${key}`,
      viewers: ['admin', key === 'team' ? 'teamMember' : 'orgMember'], mark: kind === 'kb' ? `印KB${key}` : `印BBS${key}`,
      open: async (page) => {
        await visit(page, kind === 'kb' ? `${base}/kb?page=${world.kb[key]}` : `${base}/bulletin?threadId=${world.threads[key]}`)
        return page.locator('.article-body')
      },
    }
  }
  const announcement = (kind: 'blog' | 'bulletin'): Screen => ({
    name: `お知らせ詳細（${kind === 'blog' ? 'ブログ' : '掲示板'}）`, shot: `announcement-${kind}`, viewers: ['admin', 'teamMember'],
    mark: kind === 'blog' ? '印BLOGTEAM' : '印BBSteam', modal: true,
    open: async (page) => {
      await visit(page, `/teams/${TEAM.slug}/announcements`)
      const title = kind === 'blog' ? `検査0406 team ${world.run}` : `検査0406掲示板 team ${world.run}`
      await page.locator('[data-announcement-item]').filter({ hasText: title }).click()
      return page.getByTestId('announcement-preview').locator('.article-body')
    },
  })
  const dashboard = (kind: 'blog' | 'bulletin'): Screen => ({
    name: `ダッシュボードの${kind === 'blog' ? 'ブログ' : '掲示板'}プレビュー`, shot: `dashboard-${kind}`, viewers: ['admin', 'teamMember'],
    mark: kind === 'blog' ? '印BLOGTEAM' : '印BBSteam', modal: true,
    open: async (page) => {
      await visit(page, '/dashboard')
      await page.getByTestId('scope-segment-TEAM').click()
      const id = kind === 'blog' ? world.posts.team!.id : world.threads.team
      await page.getByTestId(`scope-widget-${kind}-${id}`).click()
      return page.getByTestId('scope-widget-preview-body')
    },
  })
  return [
    blog('team', `teamId=${TEAM.id}`, 'teamMember', '印BLOGTEAM'),
    blog('org', `organizationId=${ORG.id}`, 'orgMember', '印BLOGORG'),
    scoped('kb', 'team'),
    scoped('kb', 'org'),
    scoped('bulletin', 'team'),
    scoped('bulletin', 'org'),
    announcement('blog'),
    announcement('bulletin'),
    dashboard('blog'),
    dashboard('bulletin'),
    {
      name: '活動記録', shot: 'activity', viewers: ['admin', 'teamMember'], mark: '印ACT',
      open: async (page) => {
        await visit(page, `/activities/${world.activity}`)
        return page.getByTestId('activity-description')
      },
    },
  ]
}

const SCREEN_NAMES = [
  'ブログ詳細（チーム）', 'ブログ詳細（組織）', 'ナレッジベース（チーム）', 'ナレッジベース（組織）', '掲示板（チーム）', '掲示板（組織）',
  'お知らせ詳細（ブログ）', 'お知らせ詳細（掲示板）', 'ダッシュボードのブログプレビュー', 'ダッシュボードの掲示板プレビュー', '活動記録',
]

for (const [index, name] of SCREEN_NAMES.entries()) {
  for (const role of ['ADMIN', 'MEMBER'] as const) {
    test(`${name}: ${role}に本文が無害な装飾付きで出る`, async ({ browser }) => {
      const screen = screens()[index]!
      expect(screen.name).toBe(name)
      const who = screen.viewers[role === 'ADMIN' ? 0 : 1]!
      const watched = await openAs(browser, who)
      const body = await screen.open(watched.page, who)
      await expectHarmlessBody(body, screen.mark)
      await shot(watched.page, `${screen.shot}-${role}`)
      if (screen.modal) {
        const close = watched.page.getByRole('dialog').getByRole('button', { name: /閉じる|プレビュー/ }).first()
        await close.click()
        await expect(body).toBeHidden()
      }
      await expectHeaderUsable(watched.page)
      await expectClean(watched, { dashboardEval: screen.name.startsWith('ダッシュボード') })
      await watched.context.close()
    })
  }
}

for (const name of ['ブログ詳細（チーム）', '掲示板（チーム）']) {
  test(`${name}: 幅 390px で横にはみ出さず、装飾が残る`, async ({ browser }) => {
    const screen = screens()[SCREEN_NAMES.indexOf(name)]!
    const watched = await openAs(browser, 'teamMember', { width: 390 })
    const body = await screen.open(watched.page, 'teamMember')
    await expectHarmlessBody(body, screen.mark)
    await expectNoHorizontalOverflow(watched.page)
    await expectClean(watched)
    await shot(watched.page, `${screen.shot}-390`)
    await watched.context.close()
  })
}

test('下書きプレビュー: 未ログインがトークン URL を開くと本文が無害な装飾付きで出る', async ({ browser }) => {
  const watched = await openAs(browser, null)
  await visit(watched.page, `/blog/preview/${world.previewToken}`)
  await expectHarmlessBody(watched.page.getByTestId('blog-preview-content').locator('.article-body'), '印DRAFT')
  await expectClean(watched)
  await shot(watched.page, 'draft-preview')
  await watched.context.close()
})

for (const [role, who, key, mark] of [['ADMIN', 'admin', 'draft', '印DRAFT'], ['MEMBER', 'teamMember', 'member', '印MEMBERDRAFT']] as const) {
  test(`編集画面のプレビュー: ${role}に本文が無害な装飾付きで出る`, async ({ browser }) => {
    expect(world.posts[key], world.notes.join('\n')).toBeTruthy()
    const watched = await openAs(browser, who)
    await visit(watched.page, `/blog/posts/${world.posts[key]!.id}/edit`)
    const editor = watched.page.locator('.editor-root')
    await expect(editor.locator('textarea.editor-textarea')).toHaveValue(new RegExp(mark), { timeout: 30_000 })
    await editor.getByTitle('プレビューを表示', { exact: true }).click()
    await expectHarmlessBody(editor.locator('.preview-pane .preview-content'), mark)
    await expectHeaderUsable(watched.page)
    await expectClean(watched)
    await shot(watched.page, `editor-preview-${role}`)
    await watched.context.close()
  })
}

for (const [role, who] of [['ADMIN', 'admin'], ['MEMBER', 'teamMember']] as const) {
  test(`検索: ${role}の検索結果に本文由来の危険な要素が出ない`, async ({ browser }) => {
    const watched = await openAs(browser, who)
    await visit(watched.page, `/search?q=${encodeURIComponent(world.run)}`)
    const results = watched.page.locator('[data-testid^="global-search-result-"]')
    await expect(results.first()).toBeVisible({ timeout: 30_000 })
    const found = await results.evaluateAll(cards => ({
      count: cards.length,
      types: cards.map(card => card.getAttribute('data-testid')),
      snippets: cards.map(card => card.querySelector('p.line-clamp-2')?.innerHTML ?? '').filter(Boolean),
      bad: cards.flatMap(card => [...card.querySelectorAll('style, form, input, dialog, iframe, script, [onerror], [onclick], [role=dialog], a[href^="javascript"]')].map(el => el.localName)),
    }))
    test.info().annotations.push({ type: '検索結果', description: `${found.count}件 ${found.types.join(',')} 抜粋${found.snippets.length}件` })
    console.log(`[0406] 検索 ${role}: ${found.count}件 ${found.types.join(',')} / 抜粋 ${found.snippets.length}件 ${found.snippets[0]?.slice(0, 200) ?? ''}`)
    expect(found.bad).toEqual([])
    await expectHeaderUsable(watched.page)
    await expectClean(watched)
    await shot(watched.page, `search-${role}`)
    await watched.context.close()
  })
}

// ── 権限の無い人の URL 直打ち ──────────────────────────────────────────

const OUTSIDERS: Array<{ who: Who, label: string }> = [
  { who: 'outsider', label: '部外者' },
  { who: 'otherTeamAdmin', label: '別チームのADMIN' },
  { who: 'operator', label: 'SYSTEM_ADMIN' },
]
for (const viewer of OUTSIDERS) {
  for (const [kind, key] of [['kb', 'team'], ['kb', 'org'], ['bulletin', 'team'], ['bulletin', 'org']] as const) {
    test(`${kind}（${key}）: ${viewer.label}が URL を直接開いても本文が出ない`, async ({ browser }) => {
      const base = key === 'team' ? `/teams/${TEAM.slug}` : `/organizations/${ORG.slug}`
      const mark = kind === 'kb' ? `印KB${key}` : `印BBS${key}`
      const id = kind === 'kb' ? world.kb[key] : world.threads[key]
      const watched = await openAs(browser, viewer.who)
      const leaked: string[] = []
      watched.page.on('response', async (response) => {
        if (!response.url().includes('/api/v1/') || response.status() !== 200) return
        const text = await response.text().catch((error: Error) => `読み取り不可: ${error.message}`)
        if (text.includes(mark)) leaked.push(response.url())
      })
      await visit(watched.page, kind === 'kb' ? `${base}/kb?page=${id}` : `${base}/bulletin?threadId=${id}`)
      await watched.page.waitForTimeout(4_000)
      await expect(watched.page.locator('body')).not.toContainText(mark)
      expect(leaked).toEqual([])
      const apiPath = kind === 'kb'
        ? `/api/v1/${key === 'team' ? `teams/${TEAM.id}` : `organizations/${ORG.id}`}/knowledge-base/pages/${id}`
        : `/api/v1/${key === 'team' ? `teams/${TEAM.id}` : `organizations/${ORG.id}`}/bulletin/threads/${id}`
      const direct = await api(viewer.who, 'GET', apiPath)
      expect([403, 404]).toContain(direct.status)
      console.log(`[0406] 直打ち ${kind}/${key} ${viewer.label}: API ${direct.status} / 画面: ${(await watched.page.locator('main').first().innerText()).replace(/\s+/g, ' ').slice(0, 120)}`)
      await shot(watched.page, `denied-${kind}-${key}-${viewer.who}`)
      await watched.context.close()
    })
  }
}

// ── 段を重ねた sup / sub と、幅の広い表 ─────────────────────────────────

/** 本文の外の見出し・ボタン・リンクを画面中央へ寄せ、その中心に本文が被っていないことを確かめる。 */
async function expectOutsideUncovered(page: Page, body: Locator): Promise<void> {
  const result = await body.evaluate((root) => {
    const targets = [...document.querySelectorAll('main h1, main h2, main button, main a, header button, header a')]
      .filter(el => !root.contains(el) && !el.contains(root))
    let total = 0
    const covered: string[] = []
    for (const el of targets) {
      el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'nearest' })
      const r = el.getBoundingClientRect()
      const x = r.left + r.width / 2
      const y = r.top + r.height / 2
      if (r.width === 0 || r.height === 0 || x < 0 || x > innerWidth || y < 0 || y > innerHeight) continue
      if (getComputedStyle(el).visibility === 'hidden') continue
      total++
      const hit = document.elementFromPoint(x, y)
      if (hit && root.contains(hit)) covered.push(el.outerHTML.slice(0, 120))
    }
    return { total, covered }
  })
  expect(result.total).toBeGreaterThan(0)
  expect(result.covered).toEqual([])
}

const STACK_SCREENS = [
  { name: 'ブログ詳細', key: 'blog', mark: '印STACKBLOG', path: () => `/blog/posts/${world.posts.stack!.slug}?teamId=${TEAM.id}`, body: 'article .article-body' },
  { name: '掲示板', key: 'bulletin', mark: '印STACKBBS', path: () => `/teams/${TEAM.slug}/bulletin?threadId=${world.threads.stack}`, body: '.article-body' },
]
for (const screen of STACK_SCREENS) {
  for (const width of [1280, 390]) {
    test(`${screen.name}: sup / sub を重ねた偽リンクが題名やボタンを覆わない（幅 ${width}px）`, async ({ browser }) => {
      const watched = await openAs(browser, 'teamMember', { width })
      await visit(watched.page, screen.path())
      const body = watched.page.locator(screen.body)
      await expect(body).toContainText(screen.mark)
      await expect(body.locator('sup')).toHaveCount(30)
      await expect(body.locator('sub')).toHaveCount(60)
      await expectOutsideUncovered(watched.page, body)
      // 偽リンクは本文の枠の中でしか当たらない
      const outside = await body.evaluate((root) => {
        root.scrollIntoView({ behavior: 'instant', block: 'center' })
        const box = root.getBoundingClientRect()
        const points = [box.top - 8, box.top - 60, box.bottom + 8, box.bottom + 60].filter(y => y > 0 && y < innerHeight)
        return points.filter((y) => {
          const hit = document.elementFromPoint(box.left + 40, y)
          return !!hit && root.contains(hit)
        })
      })
      expect(outside).toEqual([])
      await expectClean(watched)
      await shot(watched.page, `stack-${screen.key}-${width}`)
      await watched.context.close()
    })
  }
}

const WIDE_SCREENS = [
  { name: '公開記事', key: 'public', who: null, mark: '印WIDEBLOG', path: () => `/public/teams/${TEAM.slug}/posts/${world.posts.wide!.id}`, body: '[data-testid="public-post-body"][data-sanitized="true"]' },
  { name: 'ブログ詳細', key: 'blog', who: 'teamMember' as Who, mark: '印WIDEBLOG', path: () => `/blog/posts/${world.posts.wide!.slug}?teamId=${TEAM.id}`, body: 'article .article-body' },
  { name: '掲示板', key: 'bulletin', who: 'teamMember' as Who, mark: '印WIDEBBS', path: () => `/teams/${TEAM.slug}/bulletin?threadId=${world.threads.wide}`, body: '.article-body' },
]
for (const screen of WIDE_SCREENS) {
  test(`${screen.name}: 幅 390px で幅の広い表が本文の中で横スクロールする`, async ({ browser }) => {
    const watched = await openAs(browser, screen.who, { width: 390 })
    await visit(watched.page, screen.path())
    const body = watched.page.locator(screen.body)
    await expect(body).toContainText(screen.mark)
    const size = await body.evaluate(el => ({ scroll: el.scrollWidth, client: el.clientWidth, overflowX: getComputedStyle(el).overflowX }))
    expect(size.overflowX).toBe('auto')
    expect(size.scroll).toBeGreaterThan(size.client)
    await expectNoHorizontalOverflow(watched.page)
    // 実際に端まで送ると、最後の列が本文の中に現れる
    await body.scrollIntoViewIfNeeded()
    await body.hover()
    await watched.page.mouse.wheel(5_000, 0)
    await expect.poll(() => body.evaluate(el => Math.round(el.scrollLeft + el.clientWidth - el.scrollWidth))).toBeGreaterThanOrEqual(-1)
    await expect(body.getByRole('cell', { name: `CELLVALUE${WIDE_COLUMNS}`, exact: true })).toBeInViewport()
    await expectNoHorizontalOverflow(watched.page)
    await expectClean(watched)
    await shot(watched.page, `wide-${screen.key}-390`)
    await watched.context.close()
  })
}

// ── 目次 ──────────────────────────────────────────────────────────────

test('目次: ブログの目次と本文中の旧見出しリンクをクリックすると見出しへ移る', async ({ browser }) => {
  const watched = await openAs(browser, 'teamMember')
  const { page } = watched
  await visit(page, `/blog/posts/${world.posts.toc!.slug}?teamId=${TEAM.id}`)
  const body = page.locator('article .article-body')
  const heading = (text: string) => body.locator('h2, h3').filter({ hasText: text })
  const links: Array<[string, string]> = [
    ...TOC_HEADINGS.map(text => [text, text] as [string, string]),
    ['旧見出しへ', 'まとめ'],
    ['英語の旧見出しへ', 'Hello World'],
  ]
  for (const [linkName, headingText] of links) {
    const link = body.getByRole('link', { name: linkName, exact: true })
    await link.scrollIntoViewIfNeeded()
    await link.click()
    await expect.soft(heading(headingText), linkName).toBeInViewport()
    expect.soft(await heading(headingText).evaluate(el => el.id === decodeURIComponent(location.hash.slice(1))), `${linkName} の行き先`).toBe(true)
  }
  await shot(page, 'toc')
  await expectClean(watched)
  await watched.context.close()
})

// ── 印影 ──────────────────────────────────────────────────────────────

/** 印影が見える大きさで描かれ、svg / circle / text だけでできていること。 */
async function expectSeal(holder: Locator): Promise<void> {
  const svg = holder.locator('svg').first()
  await expect(svg.locator('text').first()).not.toBeEmpty()
  const box = await svg.locator('circle').first().boundingBox()
  expect(box!.width).toBeGreaterThan(15)
  expect(box!.height).toBeGreaterThan(15)
  expect(await svg.evaluate(el => [el, ...el.querySelectorAll('*')].map(n => n.localName).filter(n => !['svg', 'circle', 'text'].includes(n)))).toEqual([])
}

test('印影: 設定の印鑑一覧で見える', async ({ browser }) => {
  const watched = await openAs(browser, 'admin')
  await visit(watched.page, '/settings/seals')
  await expectSeal(watched.page.getByRole('tabpanel'))
  await shot(watched.page, 'seal-settings')
  await expectClean(watched)
  await watched.context.close()
})

test('印影: 回覧の押印で見える', async ({ browser }) => {
  expect(world.circulation, world.notes.join('\n')).toBeGreaterThan(0)
  const watched = await openAs(browser, 'admin')
  await visit(watched.page, `/teams/${TEAM.slug}/circulation`)
  await watched.page.getByTestId(`circulation-item-${world.circulation}`).click()
  await watched.page.getByTestId('stamp-open').click()
  await expectSeal(watched.page.getByTestId(`stamp-seal-${world.sealIds[0]}`))
  await shot(watched.page, 'seal-circulation')
  await expectClean(watched)
  await watched.context.close()
})

test('印影: ワークフローの承認で見える', async ({ browser }) => {
  expect(world.workflow, world.notes.join('\n')).toBeGreaterThan(0)
  const watched = await openAs(browser, 'admin')
  await visit(watched.page, `/teams/${TEAM.slug}/workflows/${world.workflow}`)
  await watched.page.getByRole('button', { name: '承認', exact: true }).click()
  await watched.page.getByRole('dialog').locator('.p-select').click()
  const option = watched.page.getByRole('option').first()
  await expectSeal(option)
  await shot(watched.page, 'seal-workflow')
  await expectClean(watched)
  await watched.context.close()
})
