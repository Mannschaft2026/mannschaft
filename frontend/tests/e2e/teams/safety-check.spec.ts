import { test, expect, type Page } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'
import { MOCK_PERMISSIONS, TEAM_ID, mockTeam, mockTeamFeatureApis } from './helpers'

/**
 * F03.6 緊急安否確認（モック E2E）。CMP-261225-1334 でモックを BE の実際の要求・応答の形に直した。
 *
 *  - 一覧・詳細の応答に responseStats は無い。回答数は respondedCount（管理者だけ。一般メンバーは null）
 *  - 結果は GET /{id}/results（件数と回答）、未回答者は GET /{id}/unresponded
 *  - 発動の scopeId は数値のみ。remind は 204、respond は 201
 *  - モックは状態を持ち、回答・終了が次の取得に反映される
 */
type Status = 'SAFE' | 'NEED_SUPPORT' | 'OTHER'
interface Answer { userId: number, displayName: string, status: Status, message?: string }
interface Check {
  id: number
  title: string
  message: string
  isDrill: boolean
  status: 'ACTIVE' | 'CLOSED'
  createdAt: string
  closedAt?: string
  targets: Array<{ userId: number, displayName: string }>
  answers: Answer[]
}

// 保存済みのログイン状態や実 BE に頼らず、この spec だけで認証済みの画面を開く
test.use({ storageState: { cookies: [], origins: [] }, serviceWorkers: 'block' })

const ME = 1
const USER = { id: ME, email: 'safety-check@example.invalid', fullName: '自分太郎', systemRole: 'USER', timezone: 'Asia/Tokyo', locale: 'ja' }
const MEMBERS = [
  { userId: ME, displayName: '自分太郎' },
  { userId: 2, displayName: '山田花子' },
  { userId: 3, displayName: '田中太郎' },
  { userId: 4, displayName: '鈴木一郎' },
]
const respondedAt = '2026-05-08T10:05:00+09:00'

function initialChecks(): Check[] {
  return [
    {
      id: 1,
      title: '地震発生に伴う安否確認',
      message: '震度5の地震が発生しました。全員の安否を確認します',
      isDrill: false,
      status: 'ACTIVE',
      createdAt: '2026-05-08T10:00:00+09:00',
      targets: MEMBERS,
      answers: [
        { userId: 2, displayName: '山田花子', status: 'SAFE', message: '無事です。特に被害はありません' },
        { userId: 3, displayName: '田中太郎', status: 'NEED_SUPPORT', message: '軽傷があります。サポートをお願いします' },
      ],
    },
    {
      id: 2,
      title: '台風接近に伴う安否確認',
      message: '安否確認訓練を実施します',
      isDrill: true,
      status: 'CLOSED',
      createdAt: '2026-04-01T09:00:00+09:00',
      closedAt: '2026-04-01T18:00:00+09:00',
      targets: MEMBERS.slice(1),
      answers: MEMBERS.slice(1).map(m => ({ ...m, status: 'SAFE' as const })),
    },
  ]
}

async function mockSafetyCheckApis(page: Page, role: 'ADMIN' | 'MEMBER' = 'ADMIN') {
  const checks = initialChecks()
  const requests: Array<{ method: string, path: string, body: Record<string, unknown> | null }> = []
  const admin = role === 'ADMIN'

  const toResponse = (c: Check) => {
    const mine = c.answers.find(a => a.userId === ME)
    return {
      id: c.id, scopeType: 'TEAM', scopeId: TEAM_ID, title: c.title, message: c.message, isDrill: c.isDrill, status: c.status,
      reminderIntervalMinutes: null, totalTargetCount: c.targets.length, createdBy: 9, createdAt: c.createdAt,
      closedAt: c.closedAt ?? null, closedBy: null,
      respondedCount: admin ? c.answers.length : null,
      myResponse: mine ? { status: mine.status, message: mine.message ?? null, respondedAt } : null,
    }
  }
  const toResults = (c: Check) => {
    const count = (status: Status) => c.answers.filter(a => a.status === status).length
    return {
      safetyCheckId: c.id, totalTargetCount: c.targets.length, respondedCount: c.answers.length, safeCount: count('SAFE'),
      needSupportCount: count('NEED_SUPPORT'), otherCount: count('OTHER'), unrespondedCount: c.targets.length - c.answers.length,
      responses: c.answers.map((a, i) => ({ id: c.id * 100 + i, safetyCheckId: c.id, avatarUrl: null, gpsShared: false, respondedAt, ...a })),
    }
  }

  await page.route(`**/api/v1/teams/${TEAM_ID}/me/permissions`, route =>
    route.fulfill({ json: { data: { ...MOCK_PERMISSIONS, roleName: role } } }))

  await page.route('**/api/v1/safety-checks**', async (route) => {
    const request = route.request()
    const url = new URL(request.url())
    const method = request.method()
    const body = method === 'POST' && request.postData() ? (request.postDataJSON() as Record<string, unknown>) : null
    requests.push({ method, path: url.pathname, body })
    const fail = (status: number, code: string) => route.fulfill({ status, json: { error: { code, message: code } } })

    if (url.pathname === '/api/v1/safety-checks') {
      if (method === 'POST') {
        if (!admin) return fail(403, 'COMMON_002')
        // BE 契約: scopeId は Long。slug などの文字列は 400
        if (!body || typeof body.scopeId !== 'number' || body.scopeType !== 'TEAM' || !body.title) return fail(400, 'COMMON_001')
        const created: Check = {
          id: 10, title: String(body.title), message: String(body.message ?? ''), isDrill: body.isDrill === true, status: 'ACTIVE',
          createdAt: '2026-05-09T10:00:00+09:00', targets: MEMBERS, answers: [],
        }
        checks.unshift(created)
        return route.fulfill({ status: 201, json: { data: toResponse(created) } })
      }
      // BE 契約: scopeType / scopeId（数値）は必須クエリ
      if (url.searchParams.get('scopeType') !== 'TEAM' || !/^\d+$/.test(url.searchParams.get('scopeId') ?? '')) return fail(400, 'COMMON_001')
      return route.fulfill({ json: { data: checks.map(toResponse), meta: { page: 0, size: 20, total: checks.length, totalPages: 1 } } })
    }

    const [, id, action] = url.pathname.match(/^\/api\/v1\/safety-checks\/(\d+)(?:\/(\w+))?$/) ?? []
    const check = checks.find(c => c.id === Number(id))
    if (!check) return fail(404, 'SAFETY_001')
    if (action === undefined) return route.fulfill({ json: { data: toResponse(check) } })
    if (action === 'respond') {
      if (check.status === 'CLOSED') return fail(409, 'SAFETY_002')
      if (check.answers.some(a => a.userId === ME)) return fail(409, 'SAFETY_003')
      const answer: Answer = { ...MEMBERS[0]!, status: body?.status as Status, message: body?.message as string | undefined }
      check.answers.push(answer)
      return route.fulfill({ status: 201, json: { data: { id: 1, safetyCheckId: check.id, gpsShared: false, respondedAt, ...answer } } })
    }
    if (!admin) return fail(403, 'COMMON_002')
    if (action === 'results') return route.fulfill({ json: { data: toResults(check) } })
    if (action === 'unresponded') {
      const waiting = check.targets.filter(m => !check.answers.some(a => a.userId === m.userId))
      return route.fulfill({ json: { data: waiting.map(m => ({ ...m, avatarUrl: null })) } })
    }
    if (check.status === 'CLOSED') return fail(409, 'SAFETY_002')
    if (action === 'remind') return route.fulfill({ status: 204 })
    if (action === 'close') {
      check.status = 'CLOSED'
      check.closedAt = '2026-05-08T12:00:00+09:00'
      return route.fulfill({ json: { data: toResponse(check) } })
    }
    return route.abort()
  })
  return { checks, requests }
}

async function open(page: Page, role: 'ADMIN' | 'MEMBER' = 'ADMIN', query = '') {
  await page.addInitScript((user) => {
    localStorage.setItem('currentUser', JSON.stringify(user))
    localStorage.setItem('tokenExpiresAt', String(Date.now() + 600_000))
  }, USER)
  // 画面の外枠が呼ぶ API（通知件数など）。後から登録した個別のモックが優先される
  await page.route('**/api/v1/**', (route) => {
    const { pathname } = new URL(route.request().url())
    if (/\/(users\/)?me$/.test(pathname)) return route.fulfill({ json: { data: USER } })
    if (pathname.includes('/appearance')) return route.fulfill({ json: { data: { locale: 'ja', timezone: 'Asia/Tokyo', mode: 'LIGHT' } } })
    return route.fulfill({ json: { data: [], meta: { page: 0, size: 20, total: 0, totalPages: 0 } } })
  })
  await mockTeam(page)
  await mockTeamFeatureApis(page)
  const server = await mockSafetyCheckApis(page, role)
  await page.goto(`/teams/${TEAM_ID}/safety${query}`)
  await waitForHydration(page)
  await expect(page.getByRole('heading', { name: '安否確認', exact: true })).toBeVisible({ timeout: 10_000 })
  return server
}
const row = (page: Page, id: number) => page.getByTestId(`safety-check-item-${id}`)
const detail = (page: Page) => page.getByTestId('safety-check-detail')

test.describe('F03.6: 緊急安否確認 - 一覧', () => {
  test('SC-001: 安否確認ページと選択前の案内が表示される', async ({ page }) => {
    await open(page)
    await expect(page.getByText('安否確認を選択してください')).toBeVisible()
  })

  test('SC-002: 安否確認の一覧が、受付中・終了と実施日時つきで表示される', async ({ page }) => {
    await open(page)
    await expect(row(page, 1)).toContainText('地震発生に伴う安否確認')
    await expect(row(page, 1)).toContainText('受付中')
    await expect(row(page, 1)).toContainText('2026/05/08 10:00')
    await expect(row(page, 2)).toContainText('終了')
    await expect(row(page, 2)).toContainText('2026/04/01 09:00')
  })

  test('SC-003: 訓練の安否確認にだけ訓練表示がある', async ({ page }) => {
    await open(page)
    await expect(row(page, 2)).toContainText('【訓練】')
    await expect(row(page, 1)).not.toContainText('【訓練】')
  })

  test('SC-005: 管理者の一覧に回答率が表示される', async ({ page }) => {
    await open(page)
    await expect(row(page, 1)).toContainText('回答率: 50%')
    await expect(row(page, 2)).toContainText('回答率: 100%')
  })
})

test.describe('F03.6: 緊急安否確認 - 発動', () => {
  test('SC-004: 発動ボタンは管理者にだけ表示される', async ({ page }) => {
    await open(page, 'MEMBER')
    await expect(row(page, 1)).toBeVisible()
    await expect(page.getByRole('button', { name: '安否確認を発動' })).toHaveCount(0)
  })

  test('SC-006: 訓練を数値の scopeId で発動でき、一覧と詳細に出る', async ({ page }) => {
    const { requests } = await open(page)
    await page.getByRole('button', { name: '安否確認を発動' }).click()
    const dialog = page.getByRole('dialog')
    await dialog.getByLabel('タイトル').fill('防災訓練')
    await dialog.getByLabel('詳細説明').fill('訓練です')
    await dialog.getByLabel('訓練モード').check()
    await dialog.getByRole('button', { name: '【訓練】発動する' }).click()
    await expect(dialog).toBeHidden()
    expect(requests.find(r => r.method === 'POST')?.body).toEqual({
      title: '防災訓練', message: '訓練です', scopeType: 'TEAM', scopeId: TEAM_ID, isDrill: true,
    })
    await expect(row(page, 10)).toContainText('【訓練】')
    await expect(row(page, 10)).toContainText('回答率: 0%')
    await expect(detail(page).getByRole('heading', { name: '防災訓練' })).toBeVisible()
  })

  test('SC-007: タイトルが空なら発動せずに案内が出る', async ({ page }) => {
    const { requests } = await open(page)
    await page.getByRole('button', { name: '安否確認を発動' }).click()
    await page.getByRole('dialog').getByRole('button', { name: '発動する' }).click()
    await expect(page.getByText('タイトルを入力してください')).toBeVisible()
    expect(requests.filter(r => r.method === 'POST')).toEqual([])
  })
})

test.describe('F03.6: 緊急安否確認 - 回答', () => {
  test('SC-008: ?check= で開くと詳細が表示され、行の選択で切り替わる', async ({ page }) => {
    await open(page, 'ADMIN', '?check=2')
    await expect(detail(page).getByRole('heading', { name: '台風接近に伴う安否確認' })).toBeVisible()
    await row(page, 1).focus()
    await page.keyboard.press('Enter')
    await expect(detail(page).getByRole('heading', { name: '地震発生に伴う安否確認' })).toBeVisible()
    await expect(page).toHaveURL(/[?&]check=1$/)
  })

  test('SC-010: メンバーが自分の安否を回答でき、一覧に反映される', async ({ page }) => {
    const { requests } = await open(page, 'MEMBER', '?check=1')
    await expect(row(page, 1)).toContainText('未回答')
    await expect(page.getByText('回答率')).toHaveCount(0)
    await page.getByRole('radio', { name: '支援必要' }).check()
    await page.getByLabel('メッセージ').fill('水が足りません')
    await page.getByRole('button', { name: '回答する' }).click()
    await expect(page.getByTestId('safety-my-response')).toContainText('支援必要')
    await expect(page.getByTestId('safety-my-response')).toContainText('水が足りません')
    await expect(row(page, 1)).toContainText('回答済み')
    expect(requests.filter(r => r.method === 'POST')).toEqual([
      { method: 'POST', path: '/api/v1/safety-checks/1/respond', body: { status: 'NEED_SUPPORT', message: '水が足りません' } },
    ])
    expect(requests.filter(r => /results|unresponded/.test(r.path))).toEqual([])
  })

  test('SC-018: 終了済みで未回答のメンバーには受付終了の案内が出る', async ({ page }) => {
    await open(page, 'MEMBER', '?check=2')
    await expect(page.getByText('受付は終了しました')).toBeVisible()
    await expect(page.getByRole('button', { name: '回答する' })).toHaveCount(0)
  })
})

test.describe('F03.6: 緊急安否確認 - 管理者の結果と操作', () => {
  test('SC-009: 件数・回答者の氏名とメッセージ・未回答者が表示される', async ({ page }) => {
    await open(page, 'ADMIN', '?check=1')
    await expect(page.getByTestId('safety-result-rate')).toContainText('50%')
    await expect(page.getByTestId('safety-result-safe')).toHaveText(/1\s*無事/)
    await expect(page.getByTestId('safety-result-need-support')).toHaveText(/1\s*支援必要/)
    await expect(page.getByTestId('safety-result-unresponded')).toHaveText(/2\s*未回答/)
    const answers = page.getByTestId('safety-result-responses').getByRole('listitem')
    await expect(answers).toHaveCount(2)
    await expect(answers.nth(0)).toContainText('山田花子')
    await expect(answers.nth(0)).toContainText('無事です。特に被害はありません')
    await expect(answers.nth(1)).toContainText('田中太郎')
    await expect(answers.nth(1)).toContainText('支援必要')
    await expect(page.getByTestId('safety-result-unresponded-users').getByRole('listitem')).toHaveText([/自分太郎/, /鈴木一郎/])
  })

  test('SC-011: リマインダーを送信できる', async ({ page }) => {
    const { requests } = await open(page, 'ADMIN', '?check=1')
    await page.getByRole('button', { name: 'リマインダー送信' }).click()
    await expect(page.getByText('リマインダーを送信しました')).toBeVisible()
    expect(requests.filter(r => r.method === 'POST').map(r => r.path)).toEqual(['/api/v1/safety-checks/1/remind'])
  })

  test('SC-012: 終了でき、詳細と一覧の札が変わる', async ({ page }) => {
    await open(page, 'ADMIN', '?check=1')
    page.once('dialog', dialog => dialog.accept())
    await page.getByRole('button', { name: '終了する' }).click()
    await expect(page.getByTestId('safety-check-status')).toHaveText('終了')
    await expect(row(page, 1)).toContainText('終了')
  })

  test('SC-013: 終了済みの安否確認は結果だけで、操作は表示されない', async ({ page }) => {
    await open(page, 'ADMIN', '?check=2')
    await expect(page.getByTestId('safety-result-rate')).toContainText('100%')
    await expect(page.getByRole('button', { name: 'リマインダー送信' })).toHaveCount(0)
    await expect(page.getByRole('button', { name: '終了する' })).toHaveCount(0)
  })
})

test.describe('F03.6: 緊急安否確認 - 画面幅と異常', () => {
  test('SC-019: 360px 幅で横にはみ出さず、通知から開くと回答欄が一覧より上に出る', async ({ page }) => {
    await page.setViewportSize({ width: 360, height: 740 })
    await open(page, 'ADMIN', '?check=1')
    await expect(page.getByTestId('safety-result-unresponded-users')).toBeVisible()
    expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)).toBeLessThanOrEqual(0)
    const respond = await page.getByRole('button', { name: '回答する' }).boundingBox()
    const list = await row(page, 1).boundingBox()
    expect(respond!.y).toBeLessThan(list!.y)
    // 下にある一覧から別の行を選ぶと、上に出た詳細の見出しが見える位置まで戻る
    await row(page, 2).click()
    await expect(detail(page).getByRole('heading', { name: '台風接近に伴う安否確認' })).toBeInViewport()
  })

  test('SC-017: 描画中の例外が起きず、エラー表示も出ない', async ({ page }) => {
    const errors: string[] = []
    page.on('pageerror', error => errors.push(error.message))
    await open(page, 'ADMIN', '?check=1')
    await expect(detail(page)).toBeVisible()
    await expect(page.getByTestId('safety-team-list-error-state')).toHaveCount(0)
    await expect(page.getByTestId('safety-check-detail-error')).toHaveCount(0)
    expect(errors).toEqual([])
  })
})
