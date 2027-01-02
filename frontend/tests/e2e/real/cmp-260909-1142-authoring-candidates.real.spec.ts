import { rmSync } from 'node:fs'
import path from 'node:path'
import { test, expect } from '@playwright/test'
import {
  API, FE, RUN, apiAs, createActor, createTeam, joinAsMember, must,
  openAs, gotoAndHydrate, readAssets, type Actor, type Scope,
} from './helpers/n1p1-world'

/**
 * CMP-260909-1142: 実BE/FEと専用MySQL/Valkeyを使うボード候補表示。
 * APIは前提作成・認可の裏取り・後始末のみ。対象表示はブラウザで確認し、通信をモックしない。
 * 起動済みの固定SHA環境と、webServer/setupを持たない外部Playwright設定から実行する。
 * 必須: CMP1142_REAL=1、BASE_URL/API_BASE_URL、N1P1_MYSQL_CONTAINER/DATABASE、
 * N1P1_VALKEY_CONTAINER/DB。既存共有DB・既定DBへのfixture投入は拒否する。
 */
const ledger = path.resolve('tests/e2e/.auth', `cmp1142-${RUN}-assets.json`)
const cleanup: Array<{ owner: Actor; url: string }> = []
let admin: Actor
let member: Actor
let outsider: Actor
let team: Scope
let scheduleId: number
let morningSlot: number
let eveningSlot: number

// 日付はJSTの暦日で選び、その日付を全入力と期待値で共有する。
const date = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Tokyo' })
  .format(new Date(Date.now() + 7 * 86_400_000))
const nextDate = new Date(Date.parse(`${date}T00:00:00Z`) + 86_400_000).toISOString().slice(0, 10)
const weekday = new Date(`${date}T00:00:00Z`).getUTCDay()
const morningNote = `午前の備考${RUN}`
const eveningNote = `20時から可${RUN}`
const dayNote = `日単位の備考${RUN}`
const candidatesUrl = () => `/api/v1/shifts/schedules/${scheduleId}/authoring-candidates?date=${date}`
const boardUrl = () => `/teams/${team.slug}/shifts/${scheduleId}/board`

function dedicatedEnvironment(): void {
  if (process.env.CMP1142_REAL !== '1') throw new Error('専用実機設定 CMP1142_REAL=1 が必要です')
  for (const key of ['BASE_URL', 'API_BASE_URL']) {
    const raw = process.env[key]
    if (!raw) throw new Error(`${key} の明示が必要です`)
    const url = new URL(raw)
    if (!['localhost', '127.0.0.1'].includes(url.hostname)
      || url.protocol !== 'http:' || !url.port || ['8080', '8082', '3000'].includes(url.port)) {
      throw new Error(`${key} は専用のloopbackポートに限定します`)
    }
  }
  if (API === FE) throw new Error('BEとFEは別の専用ポートにしてください')
  for (const key of ['N1P1_MYSQL_CONTAINER', 'N1P1_MYSQL_DATABASE', 'N1P1_VALKEY_CONTAINER']) {
    if (!/^cmp(?:1142|_260909_1142)[a-zA-Z0-9_-]*$/.test(process.env[key] ?? '')) {
      throw new Error(`${key} はcmp1142専用資源の明示が必要です`)
    }
  }
  if (!/^\d+$/.test(process.env.N1P1_VALKEY_DB ?? '')) throw new Error('専用ValkeyのDB番号を明示してください')
}

async function createOwned(owner: Actor, url: string, body: unknown, deleteUrl: (id: number) => string): Promise<number> {
  const response = await must(owner, 'POST', url, body)
  const id = Number(response.data.id)
  if (!Number.isSafeInteger(id) || id < 1) throw new Error('作成したfixtureのIDが不正です')
  cleanup.unshift({ owner, url: deleteUrl(id) })
  return id
}

test.describe.configure({ mode: 'serial' })
test.skip(process.env.CMP1142_REAL !== '1', 'CMP1142_REAL=1の専用実機環境から実行してください')

test.beforeAll(async () => {
  test.setTimeout(300_000)
  dedicatedEnvironment()
  admin = await createActor('c1142adm')
  member = await createActor('c1142mem')
  outsider = await createActor('c1142other')
  team = await createTeam(admin, `候補表示${RUN}`, 'PUBLIC', ledger)
  await createTeam(outsider, `別チーム${RUN}`, 'PUBLIC', ledger)
  await joinAsMember('teams', admin, team.slug, member)
  const position = await createOwned(admin, `/api/v1/shifts/positions?teamId=${team.numericId}`,
    { name: `候補受付${RUN}`, displayOrder: 1 }, (id) => `/api/v1/shifts/positions/${id}`)
  scheduleId = await createOwned(admin, `/api/v1/shifts/schedules?teamId=${team.numericId}`,
    { title: `候補シフト${RUN}`, startDate: date, endDate: nextDate }, (id) => `/api/v1/shifts/schedules/${id}`)
  const slots = `/api/v1/shifts/schedules/${scheduleId}/slots`
  morningSlot = await createOwned(admin, slots,
    { slotDate: date, startTime: '09:00:00', endTime: '12:00:00', positionId: position, requiredCount: 1 },
    (id) => `/api/v1/shifts/slots/${id}`)
  eveningSlot = await createOwned(admin, slots,
    { slotDate: date, startTime: '20:00:00', endTime: '02:00:00', endsNextDay: true, positionId: position, requiredCount: 1 },
    (id) => `/api/v1/shifts/slots/${id}`)
  await must(admin, 'POST', `/api/v1/shifts/schedules/${scheduleId}/transition?status=COLLECTING`)
  for (const [slotId, preference, note] of [
    [morningSlot, 'PREFERRED', morningNote],
    [eveningSlot, 'STRONG_REST', eveningNote],
    [null, 'AVAILABLE', dayNote],
  ] as const) {
    await createOwned(member, '/api/v1/shifts/requests', { scheduleId, slotId, slotDate: date, preference, note },
      (id) => `/api/v1/shifts/requests/${id}`)
  }
  await must(member, 'PUT', `/api/v1/shifts/availability?teamId=${team.numericId}`, {
    availabilities: [{ dayOfWeek: weekday, startTime: '20:00:00', endTime: '22:00:00', preference: 'AVAILABLE' }],
  })
  cleanup.unshift({ owner: member, url: `/api/v1/shifts/availability?teamId=${team.numericId}` })
})

test.afterAll(async () => {
  test.setTimeout(300_000)
  const failures: string[] = []
  for (const entry of [...cleanup, ...readAssets(ledger).reverse().map((asset) => ({ owner: asset.owner, url: asset.path }))]) {
    try {
      const result = await apiAs(entry.owner, 'DELETE', entry.url)
      if (![200, 204, 404].includes(result.status)) failures.push(`${entry.url}: ${result.status}`)
    } catch {
      failures.push(`${entry.url}: 後始末通信失敗`)
    }
  }
  if (failures.length === 0) rmSync(ledger, { force: true })
  expect(failures, '今回作成したfixtureの後始末').toEqual([])
})

test('ADMINのボードで同日2枠・日単位・曜日既定・備考を読み取れる', async ({ browser }) => {
  const { context, page, apiOrigins } = await openAs(browser, admin)
  try {
    const response = page.waitForResponse((res) => new URL(res.url()).pathname.endsWith('/authoring-candidates'))
    await gotoAndHydrate(page, boardUrl())
    expect((await response).status()).toBe(200)
    const dateSelect = page.getByTestId('candidate-date')
    await expect(dateSelect).toHaveValue(date)
    const row = page.getByTestId(`shift-authoring-candidate-${member.id}`)
    await expect(row).toBeVisible()
    for (const text of ['09:00', '12:00', '02:00', '22:00', '20:00', '出勤希望', 'できれば休み', '指定なし', morningNote, eveningNote, dayNote]) {
      await expect(row).toContainText(text)
    }
    // 実応答も枠IDで照合し、同日2枠を日付キーで潰していないことを確かめる。
    const body = await (await response).json()
    const candidate = (body.data.candidates as Array<{ userId: number; displayName: string; slotPreferences: Array<{ slotId: number; preference: string }> }>)
      .find((value) => value.userId === member.id)
    expect(candidate?.displayName).toBe(member.nickname)
    await expect(row.getByRole('heading')).toHaveText(member.nickname)
    expect(candidate?.slotPreferences).toEqual(expect.arrayContaining([
      expect.objectContaining({ slotId: morningSlot, preference: 'PREFERRED' }),
      expect.objectContaining({ slotId: eveningSlot, preference: 'STRONG_REST' }),
    ]))
    expect(candidate?.slotPreferences).toHaveLength(2)
    await expect(row.getByTestId('candidate-next-day')).toBeVisible()
    expect([...apiOrigins].every((origin) => origin === new URL(API).origin), 'ブラウザは専用BEへ実通信する').toBe(true)
    await page.screenshot({ path: test.info().outputPath('admin-candidates.png'), fullPage: true })

    // 狭い画面で期間の両端を選び、日跨ぎ枠が翌日の希望へ混ざらないことも確認する。
    await page.setViewportSize({ width: 390, height: 844 })
    const nextResponse = page.waitForResponse((res) => new URL(res.url()).pathname.endsWith('/authoring-candidates')
      && new URL(res.url()).searchParams.get('date') === nextDate)
    await dateSelect.selectOption(nextDate)
    expect((await nextResponse).status()).toBe(200)
    await expect(page.getByTestId('shift-authoring-candidates')).toHaveAttribute('data-state', 'loaded')
    await expect(row).toBeVisible()
    await expect(row).not.toContainText(morningNote)
    await expect(row).not.toContainText(eveningNote)
    await expect(row.getByTestId('candidate-next-day')).toHaveCount(0)
    const backResponse = page.waitForResponse((res) => new URL(res.url()).pathname.endsWith('/authoring-candidates')
      && new URL(res.url()).searchParams.get('date') === date)
    await dateSelect.selectOption(date)
    expect((await backResponse).status()).toBe(200)
    await expect(row).toContainText(dayNote)
    await expect(row.getByTestId('candidate-next-day')).toBeVisible()
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1), '狭い画面で横にはみ出さない').toBe(true)
    await page.screenshot({ path: test.info().outputPath('mobile-candidates.png'), fullPage: true })
  } finally {
    await context.close()
  }
})

test('同チームMEMBERと他チームADMINには候補パネルも候補データも出ない', async ({ browser }) => {
  for (const actor of [member, outsider]) {
    const { context, page } = await openAs(browser, actor)
    try {
      await gotoAndHydrate(page, boardUrl())
      // COLLECTINGは同チームMEMBERに枠の骨格を開く。候補パネルだけは管理者に限定する。
      if (actor === member) {
        await expect(page.getByTestId('shift-board-table')).toBeVisible()
      } else {
        await expect(page.getByTestId('shift-board-load-error').or(page.getByTestId('scope-not-found'))).toBeVisible()
      }
      await expect(page.getByTestId('shift-authoring-candidates')).toHaveCount(0)
      // 指定した合成fixtureに対する機能認可の確認のみ。
      const result = await apiAs(actor, 'GET', candidatesUrl())
      expect(result.status).toBe(actor === member ? 403 : 404)
      expect(JSON.stringify(result.body)).not.toContain(morningNote)
      expect(JSON.stringify(result.body)).not.toContain(dayNote)
      await page.screenshot({ path: test.info().outputPath(`${actor.label}-no-candidates.png`), fullPage: true })
    } finally {
      await context.close()
    }
  }
})
