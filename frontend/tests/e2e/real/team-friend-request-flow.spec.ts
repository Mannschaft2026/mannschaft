import { readFileSync, writeFileSync } from 'node:fs'
import { expect, test, type Page, type Response, type TestInfo } from '@playwright/test'
import { waitForHydration, waitForSpinnerGone } from '../helpers/wait'
import { FriendRequestFixture, openFriendActor, type FriendActor, type FriendTeam } from './helpers/team-friend-request-fixture'

/** CMP-261024-2051: 対象の申請・返し・取消はすべて実UI。APIモック禁止。 */
test.describe.configure({ mode: 'default' })
test.use({ storageState: { cookies: [], origins: [] } })
let source: FriendActor
let target: FriendActor
let member: FriendActor
let fixture: FriendRequestFixture
let a: FriendTeam
let b: FriendTeam
let candidates: FriendTeam[]
const permissionSetupHandlers = new WeakSet<Page>()
const permissionSetupLaterLabels = ['ja', 'en', 'zh', 'ko', 'es', 'de'].map(locale => {
  const messages = JSON.parse(readFileSync(new URL('../../../app/locales/' + locale + '/scope_guide.json', import.meta.url), 'utf8')) as { scopeGuide: { setup: { later: string } } }
  return messages.scopeGuide.setup.later
})

async function open(page: Page, path: string): Promise<void> {
  if (!permissionSetupHandlers.has(page)) {
    // 新規チーム管理者の初回案内は実UIで延期する。権限の設定・API迂回は行わない。
    await page.addLocatorHandler(page.getByTestId('member-permission-setup'), async dialog => {
      const mask = page.locator('.p-dialog-mask').filter({ has: dialog })
      const postpone = permissionSetupLaterLabels.map(label => dialog.getByRole('button', { name: label, exact: true })).reduce((union, button) => union.or(button))
      await postpone.click()
      await expect(dialog).not.toBeVisible()
      await expect(mask).not.toBeVisible()
    })
    permissionSetupHandlers.add(page)
  }
  await page.goto(path, { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  await waitForSpinnerGone(page)
}
async function jsonProof(info: TestInfo, name: string, value: unknown): Promise<void> {
  const file = info.outputPath(name + '.json')
  writeFileSync(file, JSON.stringify(value, null, 2), 'utf8')
  await info.attach(name, { path: file, contentType: 'application/json' })
}
async function proof(page: Page, info: TestInfo, name: string): Promise<void> {
  // list reporterでもrunner回収可能な実ファイルとして残す。
  const screenshot = info.outputPath(name + '.png')
  await page.screenshot({ path: screenshot })
  await info.attach(name, { path: screenshot, contentType: 'image/png' })
  const url = info.outputPath(name + '-url.txt')
  writeFileSync(url, page.url(), 'utf8')
  await info.attach(name + '-url', { path: url, contentType: 'text/plain' })
}
async function expectStableReviewSize(page: Page, info: TestInfo, name: string): Promise<void> {
  const review = page.getByTestId('friend-request-review')
  await page.evaluate(async () => { await document.fonts.ready })
  // Dialog enterは祖先をscaleする。boundingBox自体にはstable待機が無いため実animation完了を待つ。
  // enter class除去でcancelし得るため、finished Promiseの成否ではなく実行状態を観測する。
  await expect.poll(() => review.evaluate(element => {
    const animations: Animation[] = []
    for (let ancestor: Element | null = element; ancestor; ancestor = ancestor.parentElement) animations.push(...ancestor.getAnimations({ subtree: false }))
    return animations.filter(animation => animation.pending || animation.playState === 'running').length
  }), { message: '確認ボタンと祖先のanimationが実行中・待機中でないこと' }).toBe(0)
  await expect.poll(() => review.evaluate(async element => {
    const rect = () => { const box = element.getBoundingClientRect(); return [box.x, box.y, box.width, box.height] }
    const first = rect()
    for (let frame = 0; frame < 3; frame++) {
      await new Promise<void>(resolve => requestAnimationFrame(() => resolve()))
      if (JSON.stringify(rect()) !== JSON.stringify(first)) return false
    }
    return true
  }), { message: '確認ボタンの実描画領域が連続frameで安定すること' }).toBe(true)
  const metrics = await review.evaluate(element => {
    const box = element.getBoundingClientRect()
    const style = getComputedStyle(element)
    const ancestors: { tag: string; className: string; transform: string; animationName: string }[] = []
    for (let ancestor = element.parentElement; ancestor; ancestor = ancestor.parentElement) {
      const computed = getComputedStyle(ancestor)
      ancestors.push({ tag: ancestor.tagName, className: ancestor.className, transform: computed.transform, animationName: computed.animationName })
    }
    return { rootFontSize: getComputedStyle(document.documentElement).fontSize, minHeight: style.minHeight, offsetHeight: (element as HTMLElement).offsetHeight, bbox: { x: box.x, y: box.y, width: box.width, height: box.height }, ancestors }
  })
  await jsonProof(info, name + '-stable-metrics', metrics)
  await proof(page, info, name + '-before-size-assertion')
  expect(metrics.bbox.height).toBeGreaterThanOrEqual(44)
  expect(metrics.bbox.width).toBeGreaterThanOrEqual(44)
}
function followResponse(page: Page): Promise<Response> {
  return page.waitForResponse(r => r.request().method() === 'POST' && new URL(r.url()).pathname.endsWith('/friends/follow'))
}
async function confirmAndSend(page: Page, from: FriendTeam, to: FriendTeam, info: TestInfo): Promise<{ mutual: boolean; operationId: string }> {
  const dialog = page.getByRole('dialog')
  await expect(dialog.getByTestId('friend-request-direction')).toContainText(from.slug)
  await expect(dialog.getByTestId('friend-request-direction')).toContainText(to.slug)
  await expect(dialog.locator('textarea')).toHaveCount(0)
  await dialog.getByTestId('friend-request-review').focus()
  await page.keyboard.press('Enter')
  await proof(page, info, 'confirm-' + from.slug + '-to-' + to.slug)
  const operationResponse = page.waitForResponse(r => r.request().method() === 'POST' && new URL(r.url()).pathname === '/api/v1/teams/' + from.id + '/friends/follow-operations')
  const response = followResponse(page)
  await dialog.getByTestId('friend-follow-submit').focus()
  await page.keyboard.press('Enter')
  const [issued, result] = await Promise.all([operationResponse, response])
  expect(issued.status()).toBe(201)
  expect(issued.request().postDataJSON()).toEqual({ targetTeamSlug: to.slug })
  const operation = (await issued.json()).data as { operationId: string; targetTeamId: number }
  expect(operation.operationId).toMatch(/^[0-9a-f-]{36}$/)
  expect(operation.targetTeamId).toBe(to.id)
  expect(result.status()).toBe(201)
  expect(result.request().postDataJSON()).toEqual({ targetTeamSlug: to.slug, operationId: operation.operationId })
  expect(new URL(result.url()).pathname).toBe('/api/v1/teams/' + from.id + '/friends/follow')
  const body = (await result.json()).data as { followerTeamId: number; followedTeamId: number; mutual: boolean }
  expect(body.followerTeamId).toBe(from.id)
  expect(body.followedTeamId).toBe(to.id)
  await jsonProof(info, 'follow-result-' + from.slug + '-to-' + to.slug, body)
  await expect(dialog).toHaveCount(0)
  return { mutual: body.mutual, operationId: operation.operationId }
}
async function tab(page: Page, label: string): Promise<void> {
  await page.getByTestId('friend-list-tabs').getByText(label, { exact: true }).click()
}

test.beforeAll(async ({ browser }) => {
  test.setTimeout(240_000)
  const emails = ['SOURCE', 'TARGET', 'MEMBER'].map(r => process.env['FRIEND_' + r + '_EMAIL'])
  expect(new Set(emails).size, 'BrowserContextごとに別ユーザーが必須').toBe(3)
  source = await openFriendActor(browser, 'SOURCE')
  target = await openFriendActor(browser, 'TARGET')
  member = await openFriendActor(browser, 'MEMBER')
  for (const actor of [source, target, member]) {
    const response = await actor.page.request.get((process.env.API_BASE_URL ?? 'http://localhost:8081') + '/api/v1/me/friend-request-source-teams?targetTeamSlug=fr-precondition')
    expect(response.status()).toBe(200)
    expect((await response.json()).pagination.totalElements, '既存seed由来の管理候補が混ざらないこと').toBe(0)
  }
  fixture = new FriendRequestFixture()
  candidates = []
  for (let i = 0; i < 21; i++) candidates.push(await fixture.team(source, '申請元' + i))
  a = candidates[0]!
  b = await fixture.team(target, '受信先')
  await fixture.join(source, member, a)
  await jsonProof(test.info(), 'owned-team-ids', fixture.ownedTeams())
})

test.afterAll(async () => {
  try { if (fixture) await fixture.cleanup() }
  finally { for (const actor of [source, target, member]) if (actor) await actor.context.close() }
})

test('FR-01/08/09/12: 管理入口から申請→取消・再送→受信元を確認して返し→相互成立→UI解除が再読込後も残る', async ({ baseURL }, info) => {
  test.setTimeout(180_000)
  await open(source.page, new URL('/teams/' + a.slug + '/nav', baseURL).href)
  await source.page.getByTestId('friend-follow-button').click()
  await expect(source.page.getByTestId('friend-request-fixed-source')).toContainText(a.name)
  await source.page.getByLabel('チーム名で探す').fill(b.name)
  await source.page.getByTestId('friend-follow-candidate').filter({ hasText: b.slug }).click()
  const firstFollow = await confirmAndSend(source.page, a, b, info)
  expect(firstFollow.mutual).toBe(false)
  await tab(source.page, 'フォロー中')
  const outgoing = source.page.getByTestId('pending-follow-row').filter({ hasText: b.name })
  await expect(outgoing).toBeVisible()
  await outgoing.getByTestId('pending-follow-cancel').click()
  const cancellation = source.page.waitForResponse(r => r.request().method() === 'DELETE' && new URL(r.url()).pathname === '/api/v1/teams/' + a.slug + '/friends/follow/' + b.id)
  await source.page.getByRole('alertdialog').locator('button.p-confirmdialog-accept-button').click()
  const cancelled = await cancellation
  expect(cancelled.status()).toBe(204)
  expect(cancelled.request().postDataJSON()).toEqual({ pastForwardHandling: 'KEEP' })
  await source.page.getByRole('button', { name: 'もう一度フォロー', exact: true }).click()
  const refollow = await confirmAndSend(source.page, a, b, info)
  expect(refollow.mutual).toBe(false)
  expect(refollow.operationId).not.toBe(firstFollow.operationId)
  await source.page.reload()
  await tab(source.page, 'フォロー中')
  await expect(source.page.getByTestId('pending-follow-row').filter({ hasText: b.name })).toBeVisible()
  await open(target.page, '/teams/' + b.slug + '/nav')
  await tab(target.page, '届いた申請')
  const incoming = target.page.getByTestId('incoming-follow-row').filter({ hasText: a.slug })
  await expect(incoming).toContainText(a.name + ' → ' + b.name)
  await proof(target.page, info, 'incoming-before-response')
  await incoming.getByTestId('incoming-follow-respond').click()
  expect((await confirmAndSend(target.page, b, a, info)).mutual).toBe(true)
  await expect(target.page.getByTestId('incoming-follow-row').filter({ hasText: a.slug })).toHaveCount(0)
  await tab(target.page, 'フレンドチーム')
  await expect(target.page.getByText(a.name, { exact: true })).toBeVisible()
  await open(source.page, '/teams/' + a.slug + '/nav')
  await expect(source.page.getByText(b.name, { exact: true })).toBeVisible()
  await source.page.getByRole('button', { name: '公開設定を切替', exact: true }).click()
  await source.page.getByRole('menuitem', { name: 'フォロー解除' }).click()
  const deletion = source.page.waitForResponse(r => r.request().method() === 'DELETE' && new URL(r.url()).pathname === '/api/v1/teams/' + a.slug + '/friends/follow/' + b.id)
  await source.page.getByRole('alertdialog').locator('button.p-confirmdialog-accept-button').click()
  expect((await deletion).status()).toBe(204)
  await source.page.reload()
  await expect(source.page.getByText(b.name, { exact: true })).toHaveCount(0)
  await proof(source.page, info, 'dissolved-after-reload')
})

test('FR-02/03/08: 公開プロフィールで21候補・2ページ目の選択保持・キャンセルPOST0・選択元だけへ送信', async ({ baseURL }, info) => {
  test.setTimeout(120_000)
  const page = source.page
  await open(page, new URL('/public/teams/' + b.slug, baseURL).href)
  const candidateResponse = page.waitForResponse(r => new URL(r.url()).pathname === '/api/v1/me/friend-request-source-teams')
  await page.getByTestId('friend-request-entry').click()
  const response = await candidateResponse
  expect(response.status()).toBe(200)
  const body = await response.json()
  expect(body.pagination.totalElements).toBe(21)
  expect(body.pagination.hasNext).toBe(true)
  await expect(page.getByTestId('friend-request-review')).toBeDisabled()
  await page.getByRole('button', { name: '次のページ' }).click()
  await page.getByTestId('friend-request-source').click()
  const last = candidates[20]!
  await page.getByRole('option').filter({ hasText: last.slug }).click()
  await page.getByRole('button', { name: '前のページ' }).click()
  await expect(page.getByTestId('friend-request-source')).toContainText(last.slug)
  const sent: string[] = []
  const track = (request: import('@playwright/test').Request) => { if (request.method() === 'POST' && new URL(request.url()).pathname.endsWith('/friends/follow')) sent.push(request.url()) }
  page.on('request', track)
  await page.getByRole('dialog').getByRole('button', { name: 'キャンセル', exact: true }).click()
  expect(sent).toEqual([])
  page.off('request', track)
  await page.getByTestId('friend-request-entry').click()
  await page.getByRole('button', { name: '次のページ' }).click()
  await page.getByTestId('friend-request-source').click()
  await page.getByRole('option').filter({ hasText: last.slug }).click()
  expect((await confirmAndSend(page, last, b, info)).mutual).toBe(false)
  await open(page, '/teams/' + last.slug + '/nav')
  await tab(page, 'フォロー中')
  await expect(page.getByTestId('pending-follow-row').filter({ hasText: b.name })).toBeVisible()
  await proof(page, info, 'page2-source-persisted')
})

test('FR-02/04/07: 認可プロフィール1候補、MEMBERは0候補・管理操作なし、他チーム直URL拒否', async ({ baseURL }, info) => {
  test.setTimeout(120_000)
  await open(target.page, new URL('/teams/' + a.slug + '/info', baseURL).href)
  await target.page.getByTestId('friend-request-entry').click()
  await expect(target.page.getByTestId('friend-source-auto')).toBeVisible()
  await expect(target.page.getByTestId('friend-request-source')).toContainText(b.slug)
  await proof(target.page, info, 'authorized-profile-single-source')
  await target.page.getByRole('dialog').getByRole('button', { name: 'キャンセル', exact: true }).click()
  await open(member.page, '/public/teams/' + b.slug)
  await member.page.getByTestId('friend-request-entry').click()
  await expect(member.page.getByRole('dialog')).toContainText('申請できるチームがありません')
  await expect(member.page.getByTestId('friend-request-review')).toBeDisabled()
  await proof(member.page, info, 'member-zero-source')
  await member.page.getByRole('dialog').getByRole('button', { name: 'キャンセル', exact: true }).click()
  await open(member.page, '/teams/' + a.slug + '/nav')
  await expect(member.page.getByTestId('friend-guide-button')).toBeVisible()
  await expect(member.page.getByTestId('friend-follow-button')).toHaveCount(0)
  await expect(member.page.getByTestId('incoming-follow-list')).toHaveCount(0)
  await proof(member.page, info, 'member-direct-nav')
  await open(member.page, '/teams/' + b.slug + '/nav')
  // 他チームの直 URL は権限や所属を示唆しない共通の「見つかりません」（CMP-261125-1108）
  await expect(member.page.locator('[data-testid="scope-not-found"]')).toBeVisible()
  await expect(member.page.getByTestId('friend-forbidden')).toHaveCount(0)
  await expect(member.page.locator('.p-toast-message')).toHaveCount(0)
  await expect(member.page.getByTestId('friend-follow-button')).toHaveCount(0)
  await proof(member.page, info, 'other-team-direct-nav-forbidden')
})


test('FR-04/05: 委任MEMBERは操作可能、確認後の権限剥奪は操作発行403・再選択を要求し確定POSTしない', async ({ baseURL }, info) => {
  test.setTimeout(120_000)
  await fixture.delegate(source, member, a)
  try {
    await open(member.page, new URL('/public/teams/' + b.slug, baseURL).href)
    await member.page.getByTestId('friend-request-entry').click()
    await expect(member.page.getByTestId('friend-source-auto')).toBeVisible()
    await expect(member.page.getByTestId('friend-request-direction')).toContainText(a.slug)
    await member.page.getByTestId('friend-request-review').click()
    await fixture.revoke(source, member, a)
    const committed: string[] = []
    const track = (request: import('@playwright/test').Request) => {
      if (request.method() === 'POST' && new URL(request.url()).pathname.endsWith('/friends/follow')) {
        committed.push(request.url())
      }
    }
    member.page.on('request', track)
    try {
      const response = member.page.waitForResponse(r => r.request().method() === 'POST' && new URL(r.url()).pathname === '/api/v1/teams/' + a.id + '/friends/follow-operations')
      await member.page.getByTestId('friend-follow-submit').click()
      expect((await response).status()).toBe(403)
      await expect(member.page.getByRole('dialog')).toContainText('申請できるチームがありません')
      await expect(member.page.getByTestId('friend-request-review')).toBeDisabled()
      expect(committed).toEqual([])
    }
    finally { member.page.off('request', track) }
    await proof(member.page, info, 'revoked-source-rejected')
  }
  finally { await fixture.revoke(source, member, a) }
})

test('FR-07/10: 申請後に非公開になった元は受信一覧の行を保持し、名前・slug・リンク・フォロー返しを伏せる', async ({ baseURL }, info) => {
  test.setTimeout(120_000)
  const hidden = candidates[19]!
  await open(source.page, new URL('/teams/' + hidden.slug + '/nav', baseURL).href)
  await source.page.getByTestId('friend-follow-button').click()
  await source.page.getByLabel('URL 名で指定する').fill(b.slug)
  expect((await confirmAndSend(source.page, hidden, b, info)).mutual).toBe(false)
  // 受信元の状態変更だけを前提APIで行う。申請そのものは上の実UIから発行する。
  const changed = await source.page.request.patch((process.env.API_BASE_URL ?? 'http://localhost:8081') + '/api/v1/teams/' + hidden.slug, { data: { visibility: 'MEMBERS_AND_ABOVE', version: 0 } })
  expect(changed.status()).toBe(200)
  await open(target.page, '/teams/' + b.slug + '/nav')
  await tab(target.page, '届いた申請')
  const row = target.page.getByTestId('incoming-follow-row').filter({ has: target.page.getByTestId('incoming-follow-hidden') })
  await expect(row).toHaveCount(1)
  await expect(row).not.toContainText(hidden.name)
  await expect(row).not.toContainText(hidden.slug)
  await expect(row.getByTestId('incoming-follow-link')).toHaveCount(0)
  await expect(row.getByTestId('incoming-follow-respond')).toHaveCount(0)
  await proof(target.page, info, 'hidden-source-has-no-actions')
})


test('FR-14: 未認証プロフィール→安全なログイン復帰→再選択→キーボード送信、SSR候補0・自動POST0', async ({ browser }, info) => {
  test.setTimeout(180_000)
  await fixture.delegate(source, member, a)
  await member.context.close()
  const context = await browser.newContext({ storageState: { cookies: [], origins: [] }, viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true })
  const page = await context.newPage()
  member = { page, context, userId: member.userId }
  const sourceRequests: string[] = []
  const posts: string[] = []
  page.on('request', r => {
    if (new URL(r.url()).pathname === '/api/v1/me/friend-request-source-teams') sourceRequests.push(r.url())
    if (r.method() === 'POST' && new URL(r.url()).pathname.endsWith('/friends/follow')) posts.push(r.url())
  })
  try {
    const document = await page.goto('/public/teams/' + b.slug, { waitUntil: 'domcontentloaded' })
    const html = await document!.text()
    expect(html).not.toContain(a.slug)
    await waitForHydration(page)
    await expect(page.getByTestId('friend-request-entry')).toBeVisible()
    expect(sourceRequests).toEqual([])
    expect(posts).toEqual([])
    await page.getByTestId('friend-request-entry').focus()
    await page.keyboard.press('Enter')
    await page.waitForURL(url => url.pathname === '/login')
    const redirect = new URL(page.url()).searchParams.get('redirect')
    expect(redirect).toBe('/public/teams/' + b.slug)
    await page.locator('input#email').fill(process.env.FRIEND_MEMBER_EMAIL!)
    await page.locator('input[type="password"]').fill(process.env.TEST_USER_PASSWORD!)
    await page.getByRole('button', { name: 'ログイン', exact: true }).click()
    await page.waitForURL(url => url.pathname === '/public/teams/' + b.slug)
    await waitForHydration(page)
    expect(posts).toEqual([])
    await expect(page.getByRole('dialog')).toHaveCount(0)
    // ログイン復帰では選択/送信を復元しない。明示的に再度入口を操作する。
    await page.getByTestId('friend-request-entry').focus()
    await page.keyboard.press('Enter')
    await expect(page.getByTestId('friend-request-source')).toContainText(a.slug)
    await expect(page.getByTestId('friend-request-review')).toBeEnabled()
    await proof(page, info, 'login-return-reselected-source-mobile')
    await confirmAndSend(page, a, b, info)
    expect(posts).toHaveLength(1)
  }
  finally { await fixture.revoke(source, member, a) }
})


test('FR-14: 6言語・360/390pxで両プロフィール入口と管理画面の方向確認・横パンなし・操作領域44px', async ({ baseURL }, info) => {
  test.setTimeout(600_000)
  const names = { ja: '日本語', en: 'English', zh: '中文（简体）', ko: '한국어', es: 'Español', de: 'Deutsch' }
  // 設定を実UIで保存し、同じcontextの新規pageへ引き継ぐ。追加ログインやauthの上書きは行わない。
  for (const locale of ['en', 'zh', 'ko', 'es', 'de', 'ja'] as const) {
    const messages = JSON.parse(readFileSync(new URL('../../../app/locales/' + locale + '/friends.json', import.meta.url), 'utf8')) as { friends: { request: { title: string; review: string } } }
    await open(target.page, new URL('/settings/language', baseURL).href)
    await target.page.getByRole('combobox').first().click()
    await target.page.getByRole('option', { name: names[locale], exact: true }).click()
    const saved = target.page.waitForResponse(r => r.request().method() === 'PUT' && new URL(r.url()).pathname === '/api/v1/users/me')
    await target.page.locator('button[translate="no"]').click()
    expect((await saved).status()).toBe(200)
    const page = await target.context.newPage()
    try {
      for (const width of [360, 390]) {
        await page.setViewportSize({ width, height: 844 })
        for (const path of ['/public/teams/' + a.slug, '/teams/' + a.slug + '/info']) {
          await open(page, path)
          await expect(page.getByTestId('friend-request-entry')).toHaveText(messages.friends.request.title)
          await page.getByTestId('friend-request-entry').click()
          await expect(page.getByRole('dialog', { name: messages.friends.request.title, exact: true })).toBeVisible()
          await expect(page.getByTestId('friend-request-review')).toHaveText(messages.friends.request.review)
          await expect(page.getByTestId('friend-request-source')).toContainText(b.slug)
          await expect(page.getByTestId('friend-request-direction')).toContainText(b.slug)
          await expect(page.getByTestId('friend-request-direction')).toContainText(a.slug)
          await expect(page.getByRole('dialog')).not.toContainText('friends.request.')
          await expectStableReviewSize(page, info, locale + '-' + width + (path.startsWith('/public') ? '-public' : '-authorized'))
          expect(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true)
          await page.getByTestId('friend-request-review').focus()
          await page.keyboard.press('Enter')
          await expect(page.getByTestId('friend-follow-submit')).toBeVisible()
          await expect(page.getByTestId('friend-request-direction')).toBeVisible()
          await expect(page.getByTestId('friend-request-direction')).toContainText(b.slug)
          await expect(page.getByTestId('friend-request-direction')).toContainText(a.slug)
          await proof(page, info, locale + '-' + width + (path.startsWith('/public') ? '-public' : '-authorized'))
          await page.keyboard.press('Escape')
          await expect(page.getByRole('dialog')).toHaveCount(0)
        }
      }
      await open(page, '/teams/' + b.slug + '/nav')
      await page.getByTestId('friend-follow-button').click()
      await expect(page.getByRole('dialog', { name: messages.friends.request.title, exact: true })).toBeVisible()
      await expect(page.getByTestId('friend-request-review')).toHaveText(messages.friends.request.review)
      await page.getByTestId('friend-follow-slug-input').fill(a.slug)
      await expect(page.getByTestId('friend-request-fixed-source')).toContainText(b.slug)
      await expect(page.getByTestId('friend-request-direction')).toContainText(a.slug)
      await expect(page.getByTestId('friend-request-direction')).toContainText(b.slug)
      await expectStableReviewSize(page, info, locale + '-nav-fixed-source')
      await page.getByTestId('friend-request-review').click()
      await expect(page.getByTestId('friend-follow-submit')).toBeVisible()
      await expect(page.getByTestId('friend-request-direction')).toBeVisible()
      await expect(page.getByTestId('friend-request-direction')).toContainText(b.slug)
      await expect(page.getByTestId('friend-request-direction')).toContainText(a.slug)
      await proof(page, info, locale + '-nav-fixed-source-confirmed')
      await page.keyboard.press('Escape')
    }
    finally {
      // 子pageのfinally closeより前に残し、失敗時に無関係な親pageだけが撮影されるのを防ぐ。
      if (!page.isClosed()) await proof(page, info, locale + '-locale-page-before-close')
      await page.close()
    }
  }
})


// PRIVATE target作成は最後に限定する。先行するTARGET候補1件の前提を変えない。
test('FR-07: PRIVATEプロフィールの入口は非表示でも既知slugから実UI申請でき、受信元を本人が確認できる', async ({ baseURL }, info) => {
  test.setTimeout(180_000)
  const privateTarget = await fixture.team(target, '既知slug非公開申請先', 'MEMBERS_AND_ABOVE')
  const from = candidates[18]!
  await jsonProof(info, 'private-owned-team-id', privateTarget)
  for (const path of ['/public/teams/' + privateTarget.slug, '/teams/' + privateTarget.slug + '/info']) {
    const denied: { path: string; status: number }[] = []
    const observe = (response: Response) => {
      const pathname = new URL(response.url()).pathname
      if (pathname.includes('/teams/' + privateTarget.slug) && [403, 404].includes(response.status())) denied.push({ path: pathname, status: response.status() })
    }
    source.page.on('response', observe)
    try {
      const document = await source.page.goto(path, { waitUntil: 'domcontentloaded' })
      await waitForHydration(source.page)
      await waitForSpinnerGone(source.page)
      // loading中のentry不在を拒否成功と誤認せず、実HTTPの到着と最終エラー画面を待つ。
      await expect.poll(() => denied.length > 0 || [403, 404].includes(document?.status() ?? 0), { timeout: 30_000, message: '閲覧拒否の実HTTPを確認する' }).toBe(true)
      const profileKind = path.startsWith('/public') ? 'public' : 'info'
      await jsonProof(info, 'private-profile-denied-http-' + profileKind, { path, documentStatus: document?.status(), denied })
      if (profileKind === 'public') await expect(source.page.getByTestId('error-page')).toBeVisible()
      else await expect(source.page.getByText('情報を取得できませんでした', { exact: true })).toBeVisible()
      await expect(source.page.getByTestId('friend-request-entry')).toHaveCount(0)
      await expect(source.page.locator('body')).not.toContainText(privateTarget.name)
      await proof(source.page, info, path.startsWith('/public') ? 'private-public-profile-denied' : 'private-info-profile-denied')
    }
    finally { source.page.off('response', observe) }
  }
  await open(source.page, new URL('/teams/' + from.slug + '/nav', baseURL).href)
  await source.page.getByTestId('friend-follow-button').click()
  const lookups: string[] = []
  const observeLookup = (request: import('@playwright/test').Request) => {
    const pathname = new URL(request.url()).pathname
    if (request.method() === 'GET' && pathname.includes('/teams/' + privateTarget.slug)) lookups.push(pathname)
  }
  source.page.on('request', observeLookup)
  try {
    await source.page.getByTestId('friend-follow-slug-input').fill(privateTarget.slug)
    const dialog = source.page.getByRole('dialog')
    await expect(dialog.getByTestId('friend-request-direction')).toContainText('入力したチーム (' + privateTarget.slug + ')')
    await expect(dialog).not.toContainText(privateTarget.name)
    expect(lookups, 'slug入力からPRIVATE名を新規解決しない').toEqual([])
    expect((await confirmAndSend(source.page, from, privateTarget, info)).mutual).toBe(false)
  }
  finally { source.page.off('request', observeLookup) }
  await open(target.page, '/teams/' + privateTarget.slug + '/nav')
  await tab(target.page, '届いた申請')
  const incoming = target.page.getByTestId('incoming-follow-row').filter({ hasText: from.slug })
  await expect(incoming).toContainText(from.name + ' → ' + privateTarget.name)
  await expect(incoming.getByTestId('incoming-follow-respond')).toBeVisible()
  await proof(target.page, info, 'private-target-owner-incoming')
  await target.page.reload({ waitUntil: 'domcontentloaded' })
  await waitForHydration(target.page)
  await tab(target.page, '届いた申請')
  await expect(target.page.getByTestId('incoming-follow-row').filter({ hasText: from.slug })).toBeVisible()
})
