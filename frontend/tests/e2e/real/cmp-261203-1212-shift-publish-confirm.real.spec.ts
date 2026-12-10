import { mkdirSync } from 'node:fs'
import path from 'node:path'
import { test } from '@playwright/test'
import type { Browser, BrowserContext, Locator, Page } from '@playwright/test'
import {
  apiAs, expect, gotoAndHydrate, openAs, responseOf, sql, type Actor,
} from './helpers/n1p1-world'
import { buildWorld, statusOf, teardownWorld, todoStatusOf, type World } from './helpers/cmp261203-1212-world'

/**
 * シフト詳細画面（/shift/{id}）の「確定公開」「アーカイブ」の確認ダイアログと、チーム一覧（ShiftScheduleList）側の確認との整合の
 * 実機E2E（モックなし・実 BE・実 FE・実ブラウザ）。
 *
 * 対象（main にマージ済み）: useShiftScheduleTransitionConfirm（詳細と一覧の両方の入口で同じ確認を出す）。
 *  - 確定公開の前に確認ダイアログを出す。キャンセル・Esc では遷移 API を呼ばない
 *  - 人員不足の枠（isSlotUnderStaffed）があれば件数を警告として添え、アイコンを警告に変える。無ければ添えない
 *  - アーカイブも確認ダイアログを経る（取り消される ToDo の件数を出す）。キャンセルでは実行しない
 *  - 一覧の公開ボタンも同じ見出し・同じ本文（警告の件数を含む）を出す
 *
 * API を使うのは、ログイン・前提データの作成・後始末と、認可境界（権限なし・他テナントが遷移 API を直接叩く）の裏取りだけ。
 * 対象操作（確認ダイアログを開く・キャンセル・実行）は画面のクリックで行い、結果は画面と DB（読み取り SQL）で確かめる。
 *
 * ロール: ADMIN（権限あり）/ DEPUTY_ADMIN（MANAGE_SHIFTS 無し）と MEMBER（権限なし）/ 別チームの ADMIN（他テナント）
 *
 * 実行（cd frontend。BE 8081・FE 3001。FE は NUXT_PUBLIC_API_BASE=http://localhost:8081 NUXT_INTERNAL_API_BASE=http://localhost:8081）:
 *   BASE_URL=http://localhost:3001 API_BASE_URL=http://localhost:8081 \
 *     npx playwright test --project=chromium-real --no-deps --trace off cmp-261203-1212-shift-publish-confirm.real.spec.ts
 *   （検証 BE が既定と別の DB・Valkey DB 番号を使うときは N1P1_MYSQL_DATABASE / N1P1_VALKEY_DB を合わせる）
 * 後始末: afterAll で、作成したシフト表・チームを消し、残件 0 を SQL で確かめる。閉鎖キー FEATURE_EXTENDED_SCOPE_ENABLED を元の値へ戻す
 * （シフトは先行リリースの範囲外のため、検証用 DB で実行中だけ ON にする）。
 * 利用者はテスト専用ドメインのまま残る（削除 API が無い。他の real spec と同じ）。
 */
const EVID_DIR = process.env.EVID_DIR || path.resolve('test-results', 'cmp-261203-1212-evidence')

test.use({ storageState: { cookies: [], origins: [] } })
test.use({
  launchOptions: {
    executablePath: process.env.PW_CHROMIUM_PATH || undefined,
    args: ['--host-resolver-rules=MAP localhost 127.0.0.1'],
  },
})

let W: World
const sessions = new Map<string, { context: BrowserContext; page: Page }>()

async function sessionOf(browser: Browser, actor: Actor): Promise<Page> {
  const hit = sessions.get(actor.email)
  if (hit) return hit.page
  const { context, page } = await openAs(browser, actor)
  sessions.set(actor.email, { context, page })
  return page
}

async function shot(page: Page, name: string) {
  await page.screenshot({ path: path.join(EVID_DIR, `${name}.png`), fullPage: true })
}

const PERM_RE = /\/api\/v1\/teams\/[^/]+\/me\/permissions$/

async function visit(page: Page, p: string, wait: RegExp | null = PERM_RE): Promise<number | null> {
  const resP = wait ? responseOf(page, wait) : null
  await gotoAndHydrate(page, p)
  const status = resP ? (await resP).status() : null
  await page.waitForTimeout(800)
  return status
}

function listRow(page: Page, title: string): Locator {
  return page.locator('div.rounded-lg.border').filter({ hasText: title }).first()
}

const confirmDialog = (page: Page): Locator => page.locator('.p-confirmdialog')
const dialogMessage = (page: Page): Locator => confirmDialog(page).locator('.p-confirmdialog-message')

/** 遷移 API（POST /schedules/{id}/transition）の呼び出しを数える。 */
function countTransitions(page: Page, scheduleId: number): { readonly calls: number } {
  const counter = { calls: 0 }
  page.on('request', (r) => {
    if (r.method() === 'POST' && new URL(r.url()).pathname === `/api/v1/shifts/schedules/${scheduleId}/transition`) counter.calls++
  })
  return counter
}

function isTransition(id: number, status: string) {
  return (r: { request(): { method(): string }; url(): string }) =>
    r.request().method() === 'POST' && new URL(r.url()).pathname === `/api/v1/shifts/schedules/${id}/transition`
    && new URL(r.url()).searchParams.get('status') === status
}

function norm(text: string): string {
  return text.replace(/\s+/g, ' ').trim()
}

const PUBLISH_HEADER = 'シフトを確定公開しますか？'
const PUBLISH_BODY = '確定公開すると、メンバー全員に通知が送られ、担当者の ToDo が作成されます。'
const UNDERSTAFFED_1 = '人員が足りていない枠が 1 件あります。このまま公開してよいか確認してください。'

/** 画面で見た確認ダイアログの文言（詳細と一覧の比較に使う）。 */
const seen: Record<string, string> = {}

test.describe.configure({ mode: 'serial' })

test.beforeAll(async () => {
  test.setTimeout(600_000)
  mkdirSync(EVID_DIR, { recursive: true })
  W = await buildWorld()
  console.log(`[cmp-261203-1212] world: team=${W.teamA.slug} short=${W.sShort.id} full=${W.sFull.id} list=${W.sList.id}`)
})

test.afterAll(async () => {
  test.setTimeout(300_000)
  for (const { context } of sessions.values()) {
    try {
      await context.close()
    } catch (error) {
      console.log(`[cmp-261203-1212] context close 失敗: ${String(error)}`)
    }
  }
  const r = await teardownWorld()
  console.log(`[cmp-261203-1212] 後始末 残件: チーム=${r.teams} シフト表=${r.schedules} 失敗=${r.failures.length} 閉鎖キー=${r.scopeFlag}`)
  for (const [k, v] of Object.entries(seen)) console.log(`[cmp-261203-1212] 文言 ${k}: ${v}`)
  expect(r.failures, `削除失敗: ${r.failures.join(' / ')}`).toEqual([])
  expect(r.teams, '残ったチーム').toBe(0)
  expect(r.schedules, '残ったシフト表').toBe(0)
  expect(r.scopeFlag, '閉鎖キーを元の値へ戻した').toBe('restored')
})

// ---- 詳細画面: 確定公開（定員割れの警告・キャンセル・Esc・実行） ------------------------------------------

test('1 詳細・公開: 定員割れの枠があると警告付きの確認が出る。キャンセルと Esc では公開されず、「公開する」で公開される', async ({ browser }) => {
  test.setTimeout(600_000)
  const admin = await sessionOf(browser, W.admin)
  const calls = countTransitions(admin, W.sShort.id)
  await visit(admin, `/shift/${W.sShort.id}`)
  await expect(admin.getByTestId('shift-detail-actions')).toBeVisible({ timeout: 60_000 })
  const publishBtn = admin.getByTestId('shift-transition-PUBLISHED')

  // 確認が出る（定員割れ 1 件の警告と警告アイコン）
  await publishBtn.click()
  const dlg = confirmDialog(admin)
  await expect(dlg).toBeVisible()
  await expect(dlg).toContainText(PUBLISH_HEADER)
  await expect(dlg).toContainText(PUBLISH_BODY)
  await expect(dlg, '定員割れの警告').toContainText(UNDERSTAFFED_1)
  await expect(dlg.locator('.pi-exclamation-triangle'), '警告のアイコン').toHaveCount(1)
  seen.detailShort = norm(await dialogMessage(admin).innerText())
  await shot(admin, '01-admin-detail-publish-confirm-understaffed')

  // キャンセル: 遷移 API を呼ばない
  await dlg.getByRole('button', { name: 'キャンセル' }).click()
  await expect(dlg).toHaveCount(0)
  await admin.waitForTimeout(1000)
  expect(calls.calls, 'キャンセルでは公開 API を呼ばない').toBe(0)
  expect(statusOf(W.sShort.id)).toBe('ADJUSTING')

  // Esc で閉じても公開しない（誤タップの逃げ道）
  await publishBtn.click()
  await expect(dlg).toBeVisible()
  await admin.keyboard.press('Escape')
  await expect(dlg).toHaveCount(0)
  await admin.waitForTimeout(1000)
  expect(calls.calls, 'Esc では公開 API を呼ばない').toBe(0)
  expect(statusOf(W.sShort.id)).toBe('ADJUSTING')
  expect(todoStatusOf(W.sShort.slotId, W.member.id), '公開していないので ToDo は無い').toBe('NONE')
  await shot(admin, '02-admin-detail-after-cancel')

  // 実行
  await publishBtn.click()
  const published = admin.waitForResponse(isTransition(W.sShort.id, 'PUBLISHED'))
  await confirmDialog(admin).getByRole('button', { name: '公開する' }).click()
  expect((await published).status(), '画面からの公開は 200').toBe(200)
  expect(calls.calls, '公開 API は 1 回だけ').toBe(1)
  await expect(admin.getByText('確定済み').first()).toBeVisible()
  expect(statusOf(W.sShort.id)).toBe('PUBLISHED')
  await expect.poll(() => todoStatusOf(W.sShort.slotId, W.member.id), { timeout: 60_000 }).toBe('OPEN')
  await shot(admin, '03-admin-detail-published')
})

test('2 詳細・公開: 定員割れの無い表では警告を添えない（通常のアイコン）。キャンセルで閉じる', async ({ browser }) => {
  test.setTimeout(300_000)
  const admin = await sessionOf(browser, W.admin)
  const calls = countTransitions(admin, W.sFull.id)
  await visit(admin, `/shift/${W.sFull.id}`)
  await admin.getByTestId('shift-transition-PUBLISHED').click()
  const dlg = confirmDialog(admin)
  await expect(dlg).toContainText(PUBLISH_HEADER)
  await expect(dlg).toContainText(PUBLISH_BODY)
  await expect(dlg, '定員割れが無ければ警告は出ない').not.toContainText('人員が足りていない枠')
  await expect(dlg.locator('.pi-send'), '通常の公開アイコン').toHaveCount(1)
  seen.detailFull = norm(await dialogMessage(admin).innerText())
  await shot(admin, '04-admin-detail-publish-confirm-full')
  await dlg.getByRole('button', { name: 'キャンセル' }).click()
  await expect(dlg).toHaveCount(0)
  await admin.waitForTimeout(1000)
  expect(calls.calls).toBe(0)
  expect(statusOf(W.sFull.id)).toBe('ADJUSTING')
})

// ---- 詳細画面: アーカイブ（キャンセル・実行） ---------------------------------------------------------------

test('3 詳細・アーカイブ: 取り消される ToDo の件数付きの確認が出る。キャンセルではアーカイブせず、「アーカイブする」で実行される', async ({ browser }) => {
  test.setTimeout(300_000)
  const admin = await sessionOf(browser, W.admin)
  const calls = countTransitions(admin, W.sShort.id)
  await visit(admin, `/shift/${W.sShort.id}`)
  const archiveBtn = admin.getByTestId('shift-transition-ARCHIVED')
  await expect(archiveBtn).toBeVisible()

  const impact = responseOf(admin, new RegExp(`/api/v1/shifts/schedules/${W.sShort.id}/status-impact$`))
  await archiveBtn.click()
  expect((await impact).status()).toBe(200)
  const dlg = confirmDialog(admin)
  await expect(dlg).toContainText('シフト表をアーカイブしますか？')
  await expect(dlg).toContainText('担当者の未完了の ToDo 1 件が取り消されます。')
  seen.detailArchive = norm(await dialogMessage(admin).innerText())
  await shot(admin, '05-admin-detail-archive-confirm')
  await dlg.getByRole('button', { name: 'キャンセル' }).click()
  await expect(dlg).toHaveCount(0)
  await admin.waitForTimeout(1000)
  expect(calls.calls, 'キャンセルではアーカイブ API を呼ばない').toBe(0)
  expect(statusOf(W.sShort.id)).toBe('PUBLISHED')
  expect(todoStatusOf(W.sShort.slotId, W.member.id), 'キャンセルでは ToDo を取り消さない').toBe('OPEN')

  await archiveBtn.click()
  const archived = admin.waitForResponse(isTransition(W.sShort.id, 'ARCHIVED'))
  await confirmDialog(admin).getByRole('button', { name: 'アーカイブする' }).click()
  expect((await archived).status()).toBe(200)
  await expect(admin.getByTestId('shift-unarchive')).toBeVisible()
  expect(statusOf(W.sShort.id)).toBe('ARCHIVED')
  await expect.poll(() => todoStatusOf(W.sShort.slotId, W.member.id), { timeout: 60_000 }).toBe('CANCELLED')
  await shot(admin, '06-admin-detail-archived')
})

// ---- 一覧: 公開の確認が詳細と同じ文言・挙動であること ----------------------------------------------------

test('4 一覧・公開: 一覧の公開ボタンも詳細と同じ確認（同じ見出し・本文・定員割れの警告）を出す。キャンセルでは公開せず、「公開する」で公開される', async ({ browser }) => {
  test.setTimeout(600_000)
  const admin = await sessionOf(browser, W.admin)
  const calls = countTransitions(admin, W.sList.id)
  const callsFull = countTransitions(admin, W.sFull.id)
  await visit(admin, `/teams/${W.teamA.slug}/shifts`)
  const row = listRow(admin, W.sList.title)
  await expect(row).toBeVisible({ timeout: 60_000 })

  // 定員割れあり: 一覧の確認は枠を取りに行ってから出る
  const slotsRes = responseOf(admin, new RegExp(`/api/v1/shifts/schedules/${W.sList.id}/slots$`))
  await row.locator('button:has(.pi-send)').click()
  expect((await slotsRes).status(), '一覧の確認は枠を取得して定員割れを数える').toBe(200)
  const dlg = confirmDialog(admin)
  await expect(dlg).toContainText(PUBLISH_HEADER)
  await expect(dlg).toContainText(UNDERSTAFFED_1)
  await expect(dlg.locator('.pi-exclamation-triangle')).toHaveCount(1)
  seen.listShort = norm(await dialogMessage(admin).innerText())
  expect(seen.listShort, '一覧の本文は詳細（定員割れ 1 件）と同じ').toBe(seen.detailShort)
  await shot(admin, '07-admin-list-publish-confirm-understaffed')
  await dlg.getByRole('button', { name: 'キャンセル' }).click()
  await expect(dlg).toHaveCount(0)
  await admin.waitForTimeout(1000)
  expect(calls.calls, '一覧でもキャンセルでは公開 API を呼ばない').toBe(0)
  expect(statusOf(W.sList.id)).toBe('ADJUSTING')

  // 定員割れなし: 一覧でも警告を添えない（詳細と同じ本文）
  await listRow(admin, W.sFull.title).locator('button:has(.pi-send)').click()
  await expect(dlg).toContainText(PUBLISH_HEADER)
  await expect(dlg).not.toContainText('人員が足りていない枠')
  seen.listFull = norm(await dialogMessage(admin).innerText())
  expect(seen.listFull, '一覧の本文は詳細（定員割れなし）と同じ').toBe(seen.detailFull)
  await dlg.getByRole('button', { name: 'キャンセル' }).click()
  await expect(dlg).toHaveCount(0)
  await admin.waitForTimeout(1000)
  expect(callsFull.calls).toBe(0)

  // 実行
  await row.locator('button:has(.pi-send)').click()
  await expect(dlg).toContainText(UNDERSTAFFED_1)
  const published = admin.waitForResponse(isTransition(W.sList.id, 'PUBLISHED'))
  await dlg.getByRole('button', { name: '公開する' }).click()
  expect((await published).status(), '一覧からの公開は 200').toBe(200)
  await expect(listRow(admin, W.sList.title)).toContainText('確定済み', { timeout: 60_000 })
  expect(statusOf(W.sList.id)).toBe('PUBLISHED')
  await expect.poll(() => todoStatusOf(W.sList.slotId, W.member.id), { timeout: 60_000 }).toBe('OPEN')
  await shot(admin, '08-admin-list-published')
})

// ---- ロール横断: 権限なし（MANAGE_SHIFTS 無しの副管理者・MEMBER）・他テナント -------------------------------

for (const who of ['depNo', 'member'] as const) {
  test(`5 権限なし（${who === 'depNo' ? 'MANAGE_SHIFTS 無しの副管理者' : 'MEMBER'}）: 詳細にも一覧にも公開・アーカイブの操作が出ない。URL 直打ちでも同じで、遷移 API は 403`, async ({ browser }) => {
    test.setTimeout(300_000)
    const actor = W[who]
    const page = await sessionOf(browser, actor)
    const shortName = who === 'depNo' ? 'depno' : 'member'

    // URL 直打ち: ADJUSTING の表（sFull）の詳細
    const detail = responseOf(page, new RegExp(`/api/v1/shifts/schedules/${W.sFull.id}$`))
    await gotoAndHydrate(page, `/shift/${W.sFull.id}`)
    const detailStatus = (await detail).status()
    await page.waitForTimeout(1500)
    console.log(`[cmp-261203-1212] ${who} /shift/{ADJUSTING} 詳細取得=${detailStatus} 表示: ${norm(await page.locator('main, body').first().innerText()).slice(0, 300)}`)
    await expect(page.getByTestId('shift-detail-actions'), '管理操作の欄が出ない').toHaveCount(0)
    await expect(page.getByTestId('shift-transition-PUBLISHED')).toHaveCount(0)
    await expect(page.getByTestId('shift-transition-ARCHIVED')).toHaveCount(0)
    await shot(page, `09-${shortName}-detail-adjusting-direct-url`)

    // URL 直打ち: PUBLISHED の表（sList）の詳細（アーカイブ操作が出ない）
    await visit(page, `/shift/${W.sList.id}`, new RegExp(`/api/v1/shifts/schedules/${W.sList.id}$`))
    await expect(page.getByTestId('shift-transition-ARCHIVED')).toHaveCount(0)
    await expect(page.getByTestId('shift-detail-actions')).toHaveCount(0)
    if (who === 'depNo') {
      console.log(`[cmp-261203-1212] depNo 詳細の案内: ${norm(await page.locator('main, body').first().innerText()).slice(0, 400)}`)
    }

    // 一覧: 行に公開・アーカイブのボタンが出ない
    await visit(page, `/teams/${W.teamA.slug}/shifts`)
    await expect(page.getByText(W.sList.title)).toBeVisible({ timeout: 60_000 })
    for (const title of [W.sFull.title, W.sList.title]) {
      await expect(listRow(page, title).locator('button:has(.pi-send)'), `公開ボタンが出ない（${title}）`).toHaveCount(0)
      await expect(listRow(page, title).locator('button:has(.pi-box)'), `アーカイブボタンが出ない（${title}）`).toHaveCount(0)
    }
    await shot(page, `10-${shortName}-list`)

    // 画面から到達できない攻撃: 遷移 API を直接叩くと 403。状態は変わらない
    const pub = await apiAs(actor, 'POST', `/api/v1/shifts/schedules/${W.sFull.id}/transition?status=PUBLISHED`)
    expect(pub.status, `${who} の公開 API`).toBe(403)
    const arc = await apiAs(actor, 'POST', `/api/v1/shifts/schedules/${W.sList.id}/transition?status=ARCHIVED`)
    expect(arc.status, `${who} のアーカイブ API`).toBe(403)
    expect(statusOf(W.sFull.id)).toBe('ADJUSTING')
    expect(statusOf(W.sList.id)).toBe('PUBLISHED')
  })
}

test('6 他テナント（別チームの ADMIN）: 詳細・一覧の URL 直打ちで A の表は出ず、公開・アーカイブの操作も出ない。遷移 API は 404', async ({ browser }) => {
  test.setTimeout(300_000)
  const other = await sessionOf(browser, W.bAdmin)
  await visit(other, `/teams/${W.teamB.slug}/shifts`)
  await expect(other.getByText(W.sB.title)).toBeVisible({ timeout: 60_000 })
  await expect(other.getByText(W.sFull.title)).toHaveCount(0)

  const detail = responseOf(other, new RegExp(`/api/v1/shifts/schedules/${W.sFull.id}$`))
  await gotoAndHydrate(other, `/shift/${W.sFull.id}`)
  expect((await detail).status(), '他テナントの詳細取得は 404').toBe(404)
  await expect(other.getByTestId('shift-load-error')).toBeVisible({ timeout: 60_000 })
  await expect(other.getByTestId('shift-transition-PUBLISHED')).toHaveCount(0)
  await expect(other.getByText(W.sFull.title)).toHaveCount(0)
  console.log(`[cmp-261203-1212] 他テナント /shift/{id} 直打ちの表示: ${norm(await other.getByTestId('shift-load-error').innerText())}`)
  await shot(other, '11-other-detail-direct-url')

  const listRes = responseOf(other, /\/api\/v1\/shifts\/schedules$/)
  await gotoAndHydrate(other, `/teams/${W.teamA.slug}/shifts`)
  expect((await listRes).status(), '他テナントの一覧取得は拒否される').toBeGreaterThanOrEqual(403)
  await other.waitForTimeout(1500)
  await expect(other.getByText(W.sFull.title)).toHaveCount(0)
  await expect(other.locator('div.rounded-lg.border button:has(.pi-send)')).toHaveCount(0)
  await shot(other, '12-other-list-direct-url')

  const pub = await apiAs(W.bAdmin, 'POST', `/api/v1/shifts/schedules/${W.sFull.id}/transition?status=PUBLISHED`)
  expect(pub.status, '他テナントの公開 API').toBe(404)
  const arc = await apiAs(W.bAdmin, 'POST', `/api/v1/shifts/schedules/${W.sList.id}/transition?status=ARCHIVED`)
  expect(arc.status, '他テナントのアーカイブ API').toBe(404)
  expect(sql(`SELECT status FROM shift_schedules WHERE id IN (${W.sFull.id},${W.sList.id}) ORDER BY id;`)).toBe('ADJUSTING\nPUBLISHED')
})
