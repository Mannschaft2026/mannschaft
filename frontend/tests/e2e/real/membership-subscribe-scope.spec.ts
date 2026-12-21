import { execFileSync } from 'node:child_process'
import { mkdirSync, rmSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { test } from '@playwright/test'
import {
  API, FE, RUN, apiAs, createTeam, expect, gotoAndHydrate, joinAsMember, must, openAs, readAssets, responseOf, sql,
  type Actor, type Scope,
} from './helpers/n1p1-world'
import { activateRegisteredFixture, assertUnusedFixtureName } from './helpers/registered-fixture'

/**
 * CMP-261202-0850: 会費加入・単発決済の受益者スコープ所属チェック（実BE・実FE・実ブラウザ・モックなし）。
 *
 * - API を使うのは前提データの作成・後始末と、AC3 の「API 直叩き」確認だけ。対象操作（ペイウォール→加入ページ→カード入力、
 *   URL 直打ち）は必ず画面から行う。
 * - 前提: チーム A（ADMIN/MEMBER2名/子）・チーム B（MEMBER）・どこにも所属しない利用者・非所属の保護者（所属の子とケアリンク）。
 * - 既定の接続先は検証用 BE 8081 / 検証用 FE 3001。Stripe はテストモード鍵（中継が注入）で実 Stripe を呼ぶ。
 * - E2E_0850_KEEP_WORLD=1 のときは前提データを残し（アリシゼーション用の住民）、一覧を E2E_0850_WORLD_OUT へ書く。
 */
const PASSWORD = 'TestPass2026!'
const KEEP = process.env.E2E_0850_KEEP_WORLD === '1'
const WORLD_OUT = process.env.E2E_0850_WORLD_OUT || ''
const SHOT_DIR = process.env.E2E_0850_SHOT_DIR || path.resolve('test-results', 'shots-0850')
const LEDGER = path.resolve('tests', 'e2e', '.auth', 'cmp261202-0850-assets.json')
const TAG = `S${RUN}`
const NOT_FOUND_TEXT = 'この会費は見つからないか、加入対象外です'

async function registerActor(label: string, birthDate = '1990-01-01'): Promise<Actor> {
  const slug = label.toLowerCase().replace(/[^a-z0-9]/g, '')
  const email = `e2e-0850-${slug}-${RUN}@test.mannschaft.local`
  const nickname = `s0850${slug}${RUN}`
  assertUnusedFixtureName(sql, nickname)
  // 登録の連続試行レート制限（開発 Valkey）を解除してから登録する（n1p1-world の createActor と同じ流儀）
  execFileSync('docker', ['exec', 'mannschaft-valkey', 'valkey-cli', 'DEL', 'mannschaft:auth:register_attempt:127.0.0.1'], { stdio: 'pipe', timeout: 60_000 })
  const res = await fetch(`${API}/api/v1/auth/register`, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({
      email, password: PASSWORD, lastName: '検証', firstName: label, nickname, birth_date: birthDate,
      privacyPolicyAccepted: true, privacyPolicyVersion: '1.1.0', postalCode: '1000001', timezone: 'Asia/Tokyo', locale: 'ja',
    }),
  })
  if (res.status !== 201) throw new Error(`利用者登録失敗 ${label}: ${res.status} ${await res.text()}`)
  const id = activateRegisteredFixture(sql, nickname)
  return { label, email, password: PASSWORD, id, nickname }
}

interface World {
  adminA: Actor; memberA1: Actor; memberA2: Actor; childA: Actor
  memberB: Actor; outsider: Actor; guardian: Actor
  teamA: Scope; teamB: Scope
  itemA: number; itemOnce: number; itemB: number
  postA: number; postSlug: string
}
let W: World

test.describe.configure({ mode: 'serial' })

test.beforeAll(async () => {
  test.setTimeout(300_000)
  mkdirSync(SHOT_DIR, { recursive: true })
  const adminA = await registerActor('0850adminA')
  const adminB = await registerActor('0850adminB')
  const memberA1 = await registerActor('0850memberA1')
  const memberA2 = await registerActor('0850memberA2')
  const childA = await registerActor('0850childA', '2016-06-01')
  const memberB = await registerActor('0850memberB')
  const outsider = await registerActor('0850outsider')
  const guardian = await registerActor('0850guardian')

  const teamA = await createTeam(adminA, `0850チームA${TAG}`, 'PUBLIC', LEDGER)
  const teamB = await createTeam(adminB, `0850チームB${TAG}`, 'PUBLIC', LEDGER)
  for (const u of [memberA1, memberA2, childA]) await joinAsMember('teams', adminA, teamA.slug, u)
  await joinAsMember('teams', adminB, teamB.slug, memberB)

  const mkItem = async (admin: Actor, team: Scope, name: string, type: string) =>
    (await must(admin, 'POST', `/api/v1/teams/${team.numericId}/payment-items`, {
      name: `${name}${TAG}`, type, amount: 1200, currency: 'JPY', isActive: true,
    })).data.id as number
  const itemA = await mkItem(adminA, teamA, '0850月会費A', 'MONTHLY_FEE')
  const itemOnce = await mkItem(adminA, teamA, '0850単発A', 'ITEM')
  const itemB = await mkItem(adminB, teamB, '0850月会費B', 'MONTHLY_FEE')

  // 有料記事（チーム A のブログ記事を会費項目 A でゲート）
  const post = await must(adminA, 'POST', '/api/v1/blog/posts', {
    teamId: String(teamA.numericId), title: `0850有料記事${TAG}`, body: `0850本文${TAG}`, visibility: 'MEMBERS_ONLY', postType: 'BLOG',
  })
  await must(adminA, 'PATCH', `/api/v1/blog/posts/${post.data.id}/publish`, { status: 'PUBLISHED' })
  await must(adminA, 'PUT', `/api/v1/teams/${teamA.numericId}/content-payment-gates`, {
    contentType: 'POST', contentId: post.data.id, gates: [{ paymentItemId: itemA, isTitleHidden: false }],
  })

  // 保護者（チーム非所属）と所属の子のケアリンク（PARENT / ACTIVE）。作成 API の画面が無いため前提データとして SQL で入れる。
  W = { adminA, memberA1, memberA2, childA, memberB, outsider, guardian, teamA, teamB, itemA, itemOnce, itemB, postA: post.data.id, postSlug: post.data.content.slug }
  await seedCareLink(guardian, childA)

  if (WORLD_OUT) {
    writeFileSync(WORLD_OUT, JSON.stringify({
      password: PASSWORD, fe: FE, api: API,
      users: Object.fromEntries(Object.entries(W).filter(([, v]) => typeof v === 'object' && v !== null && 'email' in v).map(([k, v]) => [k, { id: (v as Actor).id, email: (v as Actor).email }])),
      teamA: W.teamA, teamB: W.teamB, itemA, itemOnce, itemB, postA: post.data.id,
      blogUrl: `${FE}/blog/posts/${post.data.content.slug}?teamId=${teamA.numericId}`,
    }, null, 2))
  }
})

async function seedCareLink(parent: Actor, child: Actor): Promise<void> {
  sql(`INSERT INTO user_care_links (care_recipient_user_id, watcher_user_id, care_category, relationship, is_primary, status, invited_by, confirmed_at, created_by, created_at, updated_at) VALUES (${child.id}, ${parent.id}, 'MINOR', 'PARENT', 1, 'ACTIVE', 'ADMIN', NOW(), ${parent.id}, NOW(), NOW());`)
  // 後見切替の子一覧に出ることを API で確認（出なければ前提が成立していない）
  const r = await apiAs(parent, 'GET', '/api/v1/me/guardianship/switchable-children')
  const children = (r.body?.data?.children ?? []) as Array<{ childUserId: number }>
  expect(children.map((c) => c.childUserId), `保護者の switchable-children に子が出ること: ${JSON.stringify(r.body)}`).toContain(child.id)
}

test.afterAll(async () => {
  if (KEEP) return
  for (const record of [...readAssets(LEDGER)].reverse()) {
    const r = await apiAs(record.owner, 'DELETE', record.path)
    if (![200, 204, 404].includes(r.status)) console.warn(`後始末失敗 ${record.label} -> ${r.status}`)
  }
  rmSync(LEDGER, { force: true })
})

/** Idempotency-Key ヘッダ付きの POST（apiAs はヘッダを足せないため、ここだけ素の fetch）。 */
async function postWithKey(actor: Actor, pathname: string, body: unknown): Promise<{ status: number; body: any }> { // eslint-disable-line @typescript-eslint/no-explicit-any
  const login = await fetch(`${API}/api/v1/auth/login`, {
    method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ email: actor.email, password: actor.password }),
  })
  const token = (await login.json()).data.accessToken as string
  const res = await fetch(`${API}${pathname}`, {
    method: 'POST',
    headers: { 'content-type': 'application/json', authorization: `Bearer ${token}`, 'idempotency-key': `0850-${RUN}-${Math.random().toString(36).slice(2, 10)}` },
    body: JSON.stringify(body),
  })
  const text = await res.text()
  let parsed: any = text // eslint-disable-line @typescript-eslint/no-explicit-any
  try { parsed = text ? JSON.parse(text) : null } catch { /* 本文が JSON でなければ文字列のまま */ }
  return { status: res.status, body: parsed }
}

const shot = async (page: import('@playwright/test').Page, name: string) => {
  await page.waitForTimeout(1500) // メッセージのフェードイン・Stripe iframe の描画待ち（証跡用）
  await page.screenshot({ path: path.join(SHOT_DIR, `${name}.png`), fullPage: true })
}

function counts(): { subs: number; payments: number } {
  return {
    subs: Number(sql(`SELECT COUNT(*) FROM membership_subscriptions WHERE payment_item_id IN (${W.itemA},${W.itemOnce},${W.itemB});`)),
    payments: Number(sql(`SELECT COUNT(*) FROM member_payments WHERE payment_item_id IN (${W.itemA},${W.itemOnce},${W.itemB});`)),
  }
}

async function expectUnavailable(page: import('@playwright/test').Page, shotName: string) {
  const alert = page.getByTestId('subscribe-error')
  await expect(alert).toContainText(NOT_FOUND_TEXT)
  await expect(page.getByTestId('subscribe-back-link')).toBeVisible()
  await expect(page.getByTestId('subscribe-next')).toHaveCount(0)
  await expect(page.locator('iframe[name^="__privateStripeFrame"]')).toHaveCount(0)
  await expect(page.locator('[class*="LoadingBounce"], .loading-bounce')).toHaveCount(0)
  await shot(page, shotName)
}

test('AC1 正: チーム A の MEMBER がペイウォールから加入ページへ進みカード入力（Stripe Elements）に到達する', async ({ browser }) => {
  const { context, page } = await openAs(browser, W.memberA1)
  try {
    const gate = responseOf(page, /\/api\/v1\/content-gates\/check$/)
    await gotoAndHydrate(page, `/blog/posts/${W.postSlug}?teamId=${W.teamA.numericId}`)
    expect((await gate).status()).toBe(200)
    await expect(page.getByRole('region', { name: /./ }).filter({ hasText: '0850月会費A' })).toBeVisible({ timeout: 60_000 })
    await shot(page, 'ac1-1-paywall')
    await page.getByRole('button', { name: /お支払い/ }).first().click()
    await page.waitForURL(new RegExp(`/payments/subscribe/${W.itemA}$`), { timeout: 60_000 })
    await expect(page.getByTestId('subscribe-next')).toBeVisible({ timeout: 60_000 })
    await expect(page.getByTestId('subscribe-error')).toHaveCount(0)
    await shot(page, 'ac1-2-beneficiary')
    await page.getByTestId('subscribe-next').click()
    // カード入力ステップ: Stripe Elements の iframe が実際に描画される
    await expect(page.locator('iframe[name^="__privateStripeFrame"]').first()).toBeVisible({ timeout: 90_000 })
    await expect(page.getByTestId('subscribe-error')).toHaveCount(0)
    await shot(page, 'ac1-3-card')
  } finally {
    await context.close()
  }
})

test('AC1 正（単発）: 所属 MEMBER の単発項目 checkout は所属チェックを通る（API）／非所属は 404 と同一応答', async () => {
  // 単発 checkout は Connect 受領口座が前提（本環境では未登録＝409 PAYMENT_C030 になり 201 までは進めない）。カード入力画面も持たない（Stripe Connect の Checkout Session）ため、応答のみを API で確認する。
  const ok = await postWithKey(W.memberA1, `/api/v1/payment-items/${W.itemOnce}/checkout`, { beneficiaryUserId: W.memberA1.id })
  console.log(`[0850] 単発 checkout 所属 MEMBER: ${ok.status} ${JSON.stringify(ok.body).slice(0, 300)}`)
  const out = await postWithKey(W.outsider, `/api/v1/payment-items/${W.itemOnce}/checkout`, { beneficiaryUserId: W.outsider.id })
  const missing = await postWithKey(W.outsider, `/api/v1/payment-items/999999999/checkout`, { beneficiaryUserId: W.outsider.id })
  expect(out.status).toBe(404)
  expect(out.body?.error?.code).toBe('PAYMENT_001')
  expect(out.status).toBe(missing.status)
  expect(out.body?.error?.code).toBe(missing.body?.error?.code)
  expect(out.body?.error?.message).toBe(missing.body?.error?.message)
  // 所属 MEMBER が弾かれていない（所属チェックで 404 にならない）こと。Connect 未設定の環境では別コードで失敗しうるため code を残す。
  expect(ok.body?.error?.code, '所属 MEMBER が PAYMENT_001 で弾かれていない').not.toBe('PAYMENT_001')
})

test('AC2 正: 非所属の保護者が所属の子を受益者に選んで進める', async ({ browser }) => {
  const { context, page } = await openAs(browser, W.guardian)
  try {
    const children = responseOf(page, /\/api\/v1\/me\/guardianship\/switchable-children$/)
    const item = responseOf(page, new RegExp(`/api/v1/payment-items/${W.itemA}$`))
    await gotoAndHydrate(page, `/payments/subscribe/${W.itemA}`)
    expect((await item).status(), '非所属の保護者でも子が所属なら項目を取得できる').toBe(200)
    expect((await children).status()).toBe(200)
    await expect(page.getByTestId('subscribe-next')).toBeVisible({ timeout: 60_000 })
    await expect(page.getByTestId('subscribe-error')).toHaveCount(0)
    const childRadio = page.locator('label', { hasText: '0850childA' }).or(page.locator('label', { hasText: '検証 0850childA' })).first()
    await expect(childRadio).toBeVisible({ timeout: 30_000 })
    await childRadio.click()
    await shot(page, 'ac2-1-child-selected')
    await page.getByTestId('subscribe-next').click()
    await expect(page.locator('iframe[name^="__privateStripeFrame"]').first()).toBeVisible({ timeout: 90_000 })
    await expect(page.getByTestId('subscribe-error')).toHaveCount(0)
    await shot(page, 'ac2-2-card')
  } finally {
    await context.close()
  }
})

test('AC3/AC9 負: どこにも所属しない利用者の URL 直打ち（実在 ID・不在 ID とも同一表示）', async ({ browser }) => {
  const { context, page } = await openAs(browser, W.outsider)
  try {
    const before = counts()
    for (const [id, name] of [[W.itemA, 'ac3-real-id'], [W.itemOnce, 'ac3-once-id'], [999999999, 'ac3-missing-id']] as const) {
      const item = responseOf(page, new RegExp(`/api/v1/payment-items/${id}$`))
      await gotoAndHydrate(page, `/payments/subscribe/${id}`)
      expect((await item).status()).toBe(404)
      await expectUnavailable(page, name)
      const text = await page.getByTestId('subscribe-error').innerText()
      expect(text).toContain(NOT_FOUND_TEXT)
    }
    // 戻るリンクでダッシュボードへ
    await page.getByTestId('subscribe-back-link').click()
    await page.waitForURL(/\/dashboard/, { timeout: 60_000 })
    expect(counts()).toEqual(before)
  } finally {
    await context.close()
  }
})

test('AC3 負（API 直叩き）: 非所属の subscribe・checkout は 404 PAYMENT_001 で不在 ID と同一応答・課金起票ゼロ', async () => {
  const before = counts()
  const body = { beneficiaryUserId: W.outsider.id }
  const real = await apiAs(W.outsider, 'POST', `/api/v1/payment-items/${W.itemA}/subscribe`, body)
  const missing = await apiAs(W.outsider, 'POST', `/api/v1/payment-items/999999999/subscribe`, body)
  console.log(`[0850] subscribe 実在=${real.status} ${JSON.stringify(real.body)} / 不在=${missing.status} ${JSON.stringify(missing.body)}`)
  expect(real.status).toBe(404)
  expect(real.body?.error?.code).toBe('PAYMENT_001')
  expect(real.status).toBe(missing.status)
  expect(real.body?.error?.code).toBe(missing.body?.error?.code)
  expect(real.body?.error?.message).toBe(missing.body?.error?.message)

  const co = await postWithKey(W.outsider, `/api/v1/payment-items/${W.itemA}/checkout`, { beneficiaryUserId: W.outsider.id })
  const coMissing = await postWithKey(W.outsider, `/api/v1/payment-items/999999999/checkout`, { beneficiaryUserId: W.outsider.id })
  expect(co.status).toBe(404)
  expect(co.body?.error?.code).toBe('PAYMENT_001')
  expect(co.body?.error?.message).toBe(coMissing.body?.error?.message)

  const get = await apiAs(W.outsider, 'GET', `/api/v1/payment-items/${W.itemA}`)
  const getMissing = await apiAs(W.outsider, 'GET', `/api/v1/payment-items/999999999`)
  expect(get.status).toBe(404)
  expect(get.body).toEqual(getMissing.body)
  expect(counts()).toEqual(before)
})

test('AC6 他テナント: チーム B の MEMBER がチーム A の項目 URL を直打ちしても同じ非表示', async ({ browser }) => {
  const { context, page } = await openAs(browser, W.memberB)
  try {
    const before = counts()
    const item = responseOf(page, new RegExp(`/api/v1/payment-items/${W.itemA}$`))
    await gotoAndHydrate(page, `/payments/subscribe/${W.itemA}`)
    expect((await item).status()).toBe(404)
    await expectUnavailable(page, 'ac6-other-tenant')
    // 自チームの項目は進める（対照）
    const own = responseOf(page, new RegExp(`/api/v1/payment-items/${W.itemB}$`))
    await gotoAndHydrate(page, `/payments/subscribe/${W.itemB}`)
    expect((await own).status()).toBe(200)
    await expect(page.getByTestId('subscribe-next')).toBeVisible({ timeout: 60_000 })
    expect(counts()).toEqual(before)
  } finally {
    await context.close()
  }
})
