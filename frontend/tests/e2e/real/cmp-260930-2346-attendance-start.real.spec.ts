import { test, expect, type Response } from '@playwright/test'
import {
  apiAs,
  openAs,
} from './helpers/n1p1-world'
import {
  cleanupAttendanceStartWorld,
  createAttendanceStartWorld,
  requireDedicatedAttendanceEnvironment,
  type AttendanceStartWorld,
} from './helpers/cmp-260930-2346-world'

/**
 * CMP-260930-2346 実機E2E: 記録ゼロの朝・第1時限を、担任相当の記録者が画面から始める。
 *
 * API はログイン、使い捨て前提データ、開始時のゼロ件確認、後始末だけに使用する。
 * 点呼の状態選択・送信・再読込後の確認は、実FEから実BEを呼ぶブラウザ操作で行う。
 *
 * 実行例（値は専用環境の実値に置換）:
 * BASE_URL=http://localhost:3001 API_BASE_URL=http://localhost:18081 \
 * N1P1_MYSQL_CONTAINER=cmp-260930-2346-mysql N1P1_MYSQL_DATABASE=cmp_260930_2346 \
 * CMP_260930_2346_REAL_DB=cmp_260930_2346 \
 * npx playwright test -c playwright-real.config.ts --project=chromium-real --no-deps \
 *   tests/e2e/real/cmp-260930-2346-attendance-start.real.spec.ts
 */
test.setTimeout(180_000)

let world: AttendanceStartWorld | undefined
let attendanceDate = ''

function jstYesterday(): string {
  return new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Tokyo' })
    .format(new Date(Date.now() - 86_400_000))
}

function postedEntry(response: Response): { studentUserId: number; status: string }[] {
  return response.request().postDataJSON().entries as { studentUserId: number; status: string }[]
}

function startCandidatesFor(page: import('@playwright/test').Page, kind: 'daily' | 'period'): Promise<Response> {
  const pathname = kind === 'daily'
    ? '/attendance/daily/start-candidates'
    : '/attendance/periods/1/start-candidates'
  return page.waitForResponse((response) => {
    const url = new URL(response.url())
    return response.request().method() === 'GET'
      && url.pathname.endsWith(pathname)
      && url.searchParams.get('date') === attendanceDate
  })
}

async function selectAttendanceDate(page: import('@playwright/test').Page, testId: string): Promise<void> {
  const input = page.getByTestId(testId)
  await input.fill(attendanceDate)
  await input.press('Tab')
}

async function expectEmptyBeforeStart(): Promise<void> {
  if (!world) throw new Error('実機fixtureが初期化されていません')
  const daily = await apiAs(world.recorder, 'GET', `/api/v1/teams/${world.team.slug}/attendance/daily?date=${attendanceDate}`)
  expect(daily.status, `開始前の日次一覧: ${JSON.stringify(daily.body)}`).toBe(200)
  expect(daily.body.data.records).toEqual([])

  const period = await apiAs(world.recorder, 'GET', `/api/v1/teams/${world.team.slug}/attendance/periods?date=${attendanceDate}&periodNumber=1`)
  expect(period.status, `開始前の時限一覧: ${JSON.stringify(period.body)}`).toBe(200)
  expect(period.body.data.records).toEqual([])
}

test.describe.serial('CMP-260930-2346 朝・時限点呼の初回登録 実機E2E', () => {
  test.beforeAll(async () => {
    requireDedicatedAttendanceEnvironment()
    world = await createAttendanceStartWorld()
    attendanceDate = jstYesterday()
    await expectEmptyBeforeStart()
  })

  test.afterAll(async () => {
    await cleanupAttendanceStartWorld(world)
  })

  test('AC1 朝点呼: 記録ゼロの名簿で一人を画面から登録し、再読込後も表示する', async ({ browser }, testInfo) => {
    if (!world) throw new Error('実機fixtureが初期化されていません')
    const { context, page } = await openAs(browser, world.recorder)
    await page.goto(`/teams/${world.team.slug}`, { waitUntil: 'domcontentloaded' })
    const startCandidates = startCandidatesFor(page, 'daily')
    await page.getByTestId('school-attendance-daily-roll-call-link').click()
    await expect(page).toHaveURL(new RegExp(`/teams/${world.team.slug}/school-attendance/daily-roll-call$`))
    await selectAttendanceDate(page, 'daily-roll-call-date')
    const candidatesResponse = await startCandidates
    expect(candidatesResponse.status(), await candidatesResponse.text()).toBe(200)

    const row = page.getByTestId(`roll-call-row-${world.student.id}`)
    await expect(row).toBeVisible()
    await page.getByTestId(`roll-call-row-${world.student.id}-attending`).click()

    const saved = page.waitForResponse((response) =>
      response.request().method() === 'POST' && new URL(response.url()).pathname.endsWith('/attendance/daily/roll-call'),
    )
    await page.getByTestId('daily-roll-call-submit').click()
    const saveResponse = await saved
    expect(saveResponse.status(), await saveResponse.text()).toBe(201)
    expect(postedEntry(saveResponse)).toHaveLength(1)
    expect(postedEntry(saveResponse)[0]).toMatchObject({ studentUserId: world.student.id, status: 'ATTENDING' })
    testInfo.annotations.push({ type: '朝点呼送信対象者', description: String(world.student.id) })
    await expect(page.getByTestId('daily-roll-call-summary')).toBeVisible()

    const reloadedCandidates = startCandidatesFor(page, 'daily')
    await page.reload({ waitUntil: 'domcontentloaded' })
    await selectAttendanceDate(page, 'daily-roll-call-date')
    expect((await reloadedCandidates).status()).toBe(200)
    await expect(page.getByTestId(`roll-call-row-${world.student.id}`)).toHaveAttribute('data-status', 'ATTENDING')
    await context.close()
  })

  test('AC1 時限点呼: 記録ゼロの第1時限を画面から登録し、再読込後も表示する', async ({ browser }, testInfo) => {
    if (!world) throw new Error('実機fixtureが初期化されていません')
    const { context, page } = await openAs(browser, world.recorder)
    await page.goto(`/teams/${world.team.slug}`, { waitUntil: 'domcontentloaded' })
    const startCandidates = startCandidatesFor(page, 'period')
    await page.getByTestId('school-attendance-period-attendance-link').click()
    await expect(page).toHaveURL(new RegExp(`/teams/${world.team.slug}/school-attendance/period-attendance$`))
    await selectAttendanceDate(page, 'period-attendance-date')
    const candidatesResponse = await startCandidates
    expect(candidatesResponse.status(), await candidatesResponse.text()).toBe(200)

    const row = page.getByTestId(`period-row-${world.student.id}`)
    await expect(row).toBeVisible()
    await page.getByTestId(`period-row-${world.student.id}-attending`).click()

    const saved = page.waitForResponse((response) =>
      response.request().method() === 'POST' && new URL(response.url()).pathname.endsWith('/attendance/periods/1'),
    )
    await page.getByTestId('period-attendance-submit').click()
    const saveResponse = await saved
    expect(saveResponse.status(), await saveResponse.text()).toBe(201)
    expect(postedEntry(saveResponse)).toHaveLength(1)
    expect(postedEntry(saveResponse)[0]).toMatchObject({ studentUserId: world.student.id, status: 'ATTENDING' })
    testInfo.annotations.push({ type: '時限点呼送信対象者', description: String(world.student.id) })
    await expect(page.getByTestId('period-attendance-summary')).toBeVisible()

    const reloadedCandidates = startCandidatesFor(page, 'period')
    await page.reload({ waitUntil: 'domcontentloaded' })
    await selectAttendanceDate(page, 'period-attendance-date')
    expect((await reloadedCandidates).status()).toBe(200)
    await expect(page.getByTestId(`period-row-${world.student.id}`)).toHaveAttribute('data-status', 'ATTENDING')
    await context.close()
  })

  test('AC4 権限なし: 同じ学級の一般メンバーは直URLでも開始候補・送信入口を使えない', async ({ browser }) => {
    if (!world) throw new Error('実機fixtureが初期化されていません')
    const { context, page } = await openAs(browser, world.deniedMember)
    await page.goto(`/teams/${world.team.slug}`, { waitUntil: 'domcontentloaded' })
    await expect(page.getByTestId('school-attendance-daily-roll-call-link')).toHaveCount(0)
    await expect(page.getByTestId('school-attendance-period-attendance-link')).toHaveCount(0)
    await page.goto(`/teams/${world.team.slug}/school-attendance/daily-roll-call`, { waitUntil: 'domcontentloaded' })
    await expect(page.getByTestId('school-attendance-forbidden')).toBeVisible()
    await expect(page.getByTestId(`roll-call-row-${world.student.id}`)).toHaveCount(0)
    await expect(page.getByTestId('daily-roll-call-submit')).toHaveCount(0)
    await context.close()
  })

  test('AC4 他学級: 記録者でも非所属学級の直URLでは開始候補・送信入口を使えない', async ({ browser }) => {
    if (!world) throw new Error('実機fixtureが初期化されていません')
    const { context, page } = await openAs(browser, world.recorder)
    await page.goto(`/teams/${world.otherTeam.slug}`, { waitUntil: 'domcontentloaded' })
    await expect(page.getByTestId('school-attendance-daily-roll-call-link')).toHaveCount(0)
    await expect(page.getByTestId('school-attendance-period-attendance-link')).toHaveCount(0)
    await page.goto(`/teams/${world.otherTeam.slug}/school-attendance/daily-roll-call`, { waitUntil: 'domcontentloaded' })
    await expect(page.getByTestId('school-attendance-forbidden')).toBeVisible()
    await expect(page.getByTestId('daily-roll-call-submit')).toHaveCount(0)
    await context.close()
  })
})
