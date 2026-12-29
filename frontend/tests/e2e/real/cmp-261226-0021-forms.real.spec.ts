/**
 * フォーム画面（チーム・組織の /forms）が slug の URL で動くこと — 実機 E2E（CMP-261226-0021）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - ADMIN がテンプレートを画面で作成・公開し、一般メンバーが一覧のカードを最初に押した時点で回答欄が出て、
 *     別のカード・開き直しでも正しい内容になり、回答を提出できる（チーム・組織とも。画面の URL は slug のまま）
 *   - 一般メンバーに作成ボタンは出ず、作成の API は 403
 *   - 部外者・SYSTEM_ADMIN（非所属）・未ログインは、URL を直打ちしてもテンプレートの内容を得られない
 *
 * 利用者とチーム・組織は n1p1-world の helper で毎回作り、後始末（回答・テンプレート・チーム・組織の削除と退会）まで行う。
 * 利用者の有効化に SQL を使うので、BE と同じ DB の MySQL コンテナ（N1P1_MYSQL_CONTAINER）と Valkey
 * （N1P1_VALKEY_CONTAINER）へ docker でつなげること。フォームのページは先行リリースの範囲外ルートなので、
 * 閉鎖キーが開いた環境で実行する。削除は論理削除のため、行は残る。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-261226-0021-forms.real.spec.ts -c playwright-real.config.ts --project chromium-real --no-deps
 */
import { expect, test, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import {
  API, apiAs, createActor, createOrg, createTeam, gotoAndHydrate, joinAsMember, must, openAs, writeAssets,
  type Actor, type Scope,
} from './helpers/n1p1-world'

test.use({ storageState: { cookies: [], origins: [] }, actionTimeout: 30_000 })
test.describe.configure({ mode: 'serial' })
test.setTimeout(900_000)

const LEDGER = 'tests/e2e/.auth/cmp261226-0021-forms-assets.json'
const OPERATOR = { email: 'e2e-operator@test.mannschaft.local', password: 'TestPass2026!' }
const KINDS = ['teams', 'organizations'] as const
type Kind = (typeof KINDS)[number]

let owner: Actor | undefined
let member: Actor | undefined
let outsider: Actor | undefined
const scopes: Partial<Record<Kind, Scope>> = {}
const names = (kind: Kind) => [`フォームA ${kind}`, `フォームB ${kind}`] as const
const apiBase = (kind: Kind) => `/api/v1/${kind}/${scopes[kind]!.numericId}`
const pageBase = (kind: Kind) => `/${kind}/${scopes[kind]!.slug}/forms`
const created: { kind: Kind, template: number }[] = []

test.beforeAll(async () => {
  writeAssets([], LEDGER)
  owner = await createActor('fmowner')
  member = await createActor('fmmember')
  outsider = await createActor('fmoutsider')
  scopes.teams = await createTeam(owner, `forms ${Date.now()}`, 'MEMBERS_AND_ABOVE', LEDGER)
  scopes.organizations = await createOrg(owner, `forms ${Date.now()}`, 'PRIVATE', LEDGER)
  for (const kind of KINDS) await joinAsMember(kind, owner, scopes[kind]!.slug, member)
})

test.afterAll(async () => {
  // 1件の失敗で残りの後始末を止めず、最後にまとめて失敗させる
  const failed: string[] = []
  const remove = async (actor: Actor, path: string, expected: number, body?: unknown) => {
    const { status } = await apiAs(actor, 'DELETE', path, body)
    if (status !== expected) failed.push(`${path} -> ${status}`)
  }
  for (const kind of KINDS) {
    if (!scopes[kind] || !member) continue
    const mine = await apiAs(member, 'GET', `${apiBase(kind)}/form-submissions/my?size=100`)
    if (mine.status !== 200) failed.push(`${kind} の回答一覧 -> ${mine.status}`)
    // 削除できるのは下書きだけ（提出済みは 409）。残りはスコープと利用者の削除で片づける
    else for (const s of mine.body.data as { id: number, status: string }[]) {
      if (s.status === 'DRAFT') await remove(member, `${apiBase(kind)}/form-submissions/${s.id}`, 204)
    }
  }
  for (const { kind, template } of created) await remove(owner!, `${apiBase(kind)}/form-templates/${template}`, 204)
  for (const kind of KINDS) if (scopes[kind]) await remove(owner!, `/api/v1/${kind}/${scopes[kind]!.slug}`, 204)
  for (const actor of [outsider, member, owner]) {
    if (actor) await remove(actor, '/api/v1/users/me', 200, { currentPassword: actor.password })
  }
  if (failed.length === 0) writeAssets([], LEDGER)
  expect(failed, '後始末に失敗した対象').toEqual([])
})

const named = (page: Page, name: string) => page.getByRole('button', { name, exact: true })
const respond = (page: Page, method: string, pathname: string) =>
  page.waitForResponse((r) => r.request().method() === method && new URL(r.url()).pathname === pathname, { timeout: 120_000 })

/** 画面でテンプレートを作り、公開する。slug の URL のまま、API は数値 ID で呼ばれる。 */
async function createAndPublish(page: Page, kind: Kind, name: string, label: string) {
  const path = `${apiBase(kind)}/form-templates`
  const listed = respond(page, 'GET', path)
  await gotoAndHydrate(page, `${pageBase(kind)}/templates`)
  expect((await listed).status()).toBe(200)
  await named(page, 'テンプレート作成').click()
  const dialog = page.getByRole('dialog', { name: 'フォームテンプレート作成', exact: true })
  await dialog.getByPlaceholder('フォーム名', { exact: true }).fill(name)
  await named(page, 'フィールド追加').click()
  await dialog.getByPlaceholder('ラベル', { exact: true }).fill(label)
  await dialog.getByPlaceholder('プレースホルダー', { exact: true }).fill(`${label}を入力`)
  const saved = respond(page, 'POST', path)
  await dialog.getByRole('button', { name: '作成', exact: true }).click()
  const response = await saved
  expect(response.status()).toBe(201)
  const id = ((await response.json()) as { data: { id: number } }).data.id
  created.push({ kind, template: id })
  const row = page.getByRole('row').filter({ hasText: name })
  await expect(row).toContainText('下書き')
  const published = respond(page, 'POST', `${path}/${id}/publish`)
  await row.getByRole('button', { name: '公開', exact: true }).click()
  await page.getByRole('alertdialog').locator('.p-confirmdialog-accept-button').click()
  expect((await published).status()).toBe(200)
  await expect(row).toContainText('公開')
  expect(new URL(page.url()).pathname).toBe(`${pageBase(kind)}/templates`)
  return id
}

for (const kind of KINDS) {
  test(`${kind}: ADMIN が作成・公開し、メンバーが最初の1回目から回答して提出できる`, async ({ browser }) => {
    const [nameA, nameB] = names(kind)
    const admin = await openAs(browser, owner!)
    const answerer = await openAs(browser, member!)
    try {
      const idA = await createAndPublish(admin.page, kind, nameA, '項目A')
      await createAndPublish(admin.page, kind, nameB, '項目B')

      const page = answerer.page
      await gotoAndHydrate(page, pageBase(kind))
      const dialog = page.getByRole('dialog', { name: '回答を提出', exact: true })
      const card = (name: string) => page.getByRole('main').last().getByText(name, { exact: true })
      const shows = async (label: string, other: string) => {
        await expect(dialog.getByPlaceholder(`${label}を入力`).first()).toBeVisible()
        await expect(dialog.getByPlaceholder(`${other}を入力`)).toHaveCount(0)
      }
      const cancel = async () => {
        await dialog.getByRole('button', { name: 'キャンセル', exact: true }).click()
        await expect(dialog).toHaveCount(0)
      }
      // 最初に押した時点で内容が出る → 別のテンプレートへ切替 → 開き直し
      await card(nameA).click()
      await shows('項目A', '項目B')
      await cancel()
      await card(nameB).click()
      await shows('項目B', '項目A')
      await cancel()
      await card(nameA).click()
      await shows('項目A', '項目B')

      await dialog.getByPlaceholder('項目Aを入力').first().fill('回答です')
      const submitted = respond(page, 'POST', `${apiBase(kind)}/form-submissions`)
      await dialog.getByRole('button', { name: '提出', exact: true }).click()
      const response = await submitted
      expect(response.status()).toBe(201)
      expect(response.request().postDataJSON()).toMatchObject({ templateId: idA, submitImmediately: true })
      expect(((await response.json()) as { data: { status: string } }).data.status).toBe('SUBMITTED')
      await expect(dialog).toHaveCount(0)
      await expect(page.getByRole('row').filter({ hasText: '提出済' })).toHaveCount(1)
      expect(new URL(page.url()).pathname).toBe(pageBase(kind))

      // 権限のないメンバー: 管理画面は「ご利用いただけません」になり管理の API を呼ばない。作成ボタンは出ず、API も 403
      const permissions = page.waitForResponse((r) => r.url().endsWith('/me/permissions'), { timeout: 120_000 })
      const adminCalls: string[] = []
      page.on('request', (r) => {
        if (/\/form-(templates|submissions)/.test(r.url()) && r.method() !== 'OPTIONS') adminCalls.push(r.url())
      })
      await gotoAndHydrate(page, `${pageBase(kind)}/templates`)
      await permissions
      await expect(page.getByTestId('load-error-state')).toContainText('この画面をご利用いただけません')
      await expect(named(page, 'テンプレート作成')).toHaveCount(0)
      expect(adminCalls).toEqual([])
      expect((await apiAs(member!, 'GET', `${apiBase(kind)}/form-templates`)).status).toBe(200)
      const denied = await apiAs(member!, 'POST', `${apiBase(kind)}/form-templates`, { name: '権限なし' })
      expect(denied.status).toBe(403)
    } finally {
      await admin.context.close()
      await answerer.context.close()
    }
  })

  test(`${kind}: 部外者・SYSTEM_ADMIN・未ログインは URL を直打ちしても中身を見られない`, async ({ browser }) => {
    await must(owner!, 'GET', `${apiBase(kind)}/form-templates`)
    for (const actor of [outsider!, OPERATOR, null]) {
      for (const path of [pageBase(kind), `${pageBase(kind)}/templates`]) {
        const context = await browser.newContext({ storageState: { cookies: [], origins: [] }, locale: 'ja-JP' })
        const page = await context.newPage()
        if (actor) await loginViaApi(page, actor, { apiBaseUrl: API })
        const statuses: number[] = []
        page.on('response', (r) => {
          if (/\/form-(templates|submissions)/.test(r.url()) && r.request().method() !== 'OPTIONS') statuses.push(r.status())
        })
        await page.goto(path, { waitUntil: 'domcontentloaded', timeout: 180_000 })
        if (!actor) await page.waitForURL(/\/login/, { timeout: 120_000 })
        else {
          // 画面ごと「見つかりません」になるか、取得の失敗が空一覧と区別して出る
          await expect(page.getByTestId('scope-not-found').or(page.getByTestId(/^(form.*|load)-error-state$/)).first())
            .toBeVisible({ timeout: 120_000 })
        }
        for (const name of names(kind)) await expect(page.getByText(name)).toHaveCount(0)
        expect(statuses.filter((s) => ![401, 403, 404].includes(s)), `${actor?.email} ${path}`).toEqual([])
        await context.close()
      }
      const direct = await apiAs(actor, 'GET', `${apiBase(kind)}/form-templates`)
      expect(actor ? [403, 404] : [401]).toContain(direct.status)
    }
  })
}
