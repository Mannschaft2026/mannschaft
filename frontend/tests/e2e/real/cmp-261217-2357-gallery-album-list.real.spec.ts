import {
  expect,
  request as pwRequest,
  test,
  type APIRequestContext,
  type Browser,
  type BrowserContext,
  type Page,
} from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

/**
 * 実機E2E（モックなし・実 BE・実 FE）: CMP-261217-2357 ギャラリーのアルバム一覧が常に 400 で空になる件。
 * FE #6003（teamId / organizationId の数値 ID で呼ぶ・失敗は空表示にせずエラー区画＋再試行）と
 * BE #6005（入力契約）の合流後の、利用者が見る画面を確かめる。
 *
 * 前提: `backend/scripts/seed-e2e-data.js` の投入済み DB・BE(8081)・FE(3001, NUXT_API_PROXY=true)。
 *   チーム fc-u-18(id=1): ADMIN=e2e-admin / MEMBER=e2e-user / SUPPORTER=e2e-supporter
 *   チーム fc-u-15(id=2): ADMIN=e2e-dummy-6（= 他テナント）
 *   組織 id=1 JFA: ADMIN=e2e-admin / 組織 id=4: ADMIN=e2e-dummy-1（アルバム 0 件の組織）
 *   部外者: e2e-outsider（どこにも所属しない）
 *
 * 前提データ（アルバム・招待による所属）と後始末は API。対象操作（一覧の表示・切替・再試行）はすべて画面から踏む。
 * 取得失敗時のエラー区画と再試行は、モックを使わないこの spec には含めない（vitest の GalleryAlbumGrid.spec.ts が確認済み。実際に BE を止めた手動確認は PR #6011 本文）。
 */

const API = process.env.API_BASE_URL ?? 'http://localhost:8081'
const PASSWORD = 'TestPass2026!'
const U = {
  admin: 'e2e-admin@test.mannschaft.local', // チーム1 ADMIN・組織1 ADMIN
  member: 'e2e-user@test.mannschaft.local', // チーム1 MEMBER
  supporter: 'e2e-supporter@test.mannschaft.local', // チーム1 SUPPORTER
  outsider: 'e2e-outsider@test.mannschaft.local',
  team2Admin: 'e2e-dummy-6@test.mannschaft.local', // チーム2 ADMIN（チーム1 には所属しない＝他テナント）
  org4Admin: 'e2e-dummy-1@test.mannschaft.local', // 組織4 ADMIN（組織1 には所属しない＝他テナント。チーム1 の ADMIN でもある）
  org5Admin: 'e2e-dummy-10@test.mannschaft.local', // 組織5 ADMIN（チーム1・組織1 のどちらにも所属しない＝他テナント）
  orgMember: 'e2e-dummy-2@test.mannschaft.local', // 組織1 には招待で MEMBER 参加させる
}
const TEAM1 = { id: 1, slug: 'fc-u-18', name: 'FC東京U-18（テスト）' }
const TEAM2 = { id: 2, slug: 'fc-u-15', name: 'FC東京U-15（テスト）' }
const ORG1 = { id: 1, slug: 's-f78916b0' }
const ORG4 = { id: 4, slug: 's-c6151c64' }
const ROLE_MEMBER = 4

const sfx = Date.now()
const T = {
  t1All: `e2e2357 T1全員 ${sfx}`,
  t1Sup: `e2e2357 T1サポーター以上 ${sfx}`,
  t1Adm: `e2e2357 T1管理者のみ ${sfx}`,
  t2All: `e2e2357 T2全員 ${sfx}`,
  o1All: `e2e2357 O1全員 ${sfx}`,
  o1Adm: `e2e2357 O1管理者のみ ${sfx}`,
}

let api: APIRequestContext
const tokens: Record<string, string> = {}
const userIds: Record<string, number> = {}
/** 登録済みユーザーの ID を返す。未登録なら値が無いまま後続に流さず、どのユーザーか分かる例外で止める。 */
function requireUserId(name: string): number {
  const id = userIds[name]
  if (id === undefined) throw new Error(`userIds に ${name} の ID がありません（ユーザー登録より前に参照）`)
  return id
}
const createdAlbums: { id: number; owner: string }[] = []
/** 発行した招待トークン。参加の成否にかかわらず後始末で失効させる（発行直後・参加より前に記録する）。 */
const issuedInvites: {
  kind: 'teams' | 'organizations'
  slug: string
  id: number
  owner: string
}[] = []
/** 今回の実行で増やした可能性のある所属（参加の前に「もともとあったか」を記録する。参加の要求が失敗しても後始末で確認する）。 */
const joinedMemberships: {
  kind: 'teams' | 'organizations'
  slug: string
  userId: number
  owner: string
}[] = []

async function isMember(
  kind: 'teams' | 'organizations',
  slug: string,
  viewer: string,
  userId: number,
): Promise<boolean> {
  const res = await api.get(`/api/v1/${kind}/${slug}/members?size=1000`, { headers: auth(viewer) })
  expect(res.status(), `${kind}/${slug} のメンバー一覧`).toBe(200)
  const body = (await res.json()) as { data: { userId: number }[] }
  return body.data.some((m) => m.userId === userId)
}

async function login(email: string): Promise<string> {
  const res = await api.post('/api/v1/auth/login', { data: { email, password: PASSWORD } })
  expect(res.status(), `${email} のログイン`).toBe(200)
  const token = ((await res.json()).data as { accessToken: string }).accessToken
  const me = await api.get('/api/v1/users/me', { headers: { Authorization: `Bearer ${token}` } })
  userIds[email] = ((await me.json()).data as { id: number }).id
  return token
}
const auth = (email: string) => ({ Authorization: `Bearer ${tokens[email]}` })

async function createAlbum(
  owner: string,
  scope: { teamId: number } | { organizationId: number },
  title: string,
  visibility: string,
) {
  const res = await api.post('/api/v1/gallery/albums', {
    headers: auth(owner),
    data: { ...scope, title, visibility },
  })
  expect(res.status(), `アルバム作成 ${title}`).toBe(201)
  createdAlbums.push({ id: ((await res.json()).data as { id: number }).id, owner })
}

async function joinByInvite(
  kind: 'teams' | 'organizations',
  slug: string,
  inviter: string,
  joiner: string,
) {
  // 参加の前に所属の有無を確かめ、もともと無い場合だけ後始末の対象にする（参加の途中失敗でも所属が残りうるため）。
  expect(await isMember(kind, slug, inviter, requireUserId(joiner)), '参加前の所属').toBe(false)
  joinedMemberships.push({ kind, slug, userId: requireUserId(joiner), owner: inviter })
  const inv = await api.post(`/api/v1/${kind}/${slug}/invite-tokens`, {
    headers: auth(inviter),
    data: { roleId: ROLE_MEMBER, maxUses: 1, expiresIn: '1d' },
  })
  expect(inv.status(), '招待トークン作成').toBe(201)
  const issued = (await inv.json()).data as { token: string; id: number }
  issuedInvites.push({ kind, slug, id: issued.id, owner: inviter })
  const token = issued.token
  const join = await api.post(`/api/v1/invite/${token}/join`, { headers: auth(joiner) })
  expect(join.status(), '招待での参加').toBe(200)
}

/**
 * ログイン試行は BE の rate limit（同一メール・同一 IP で一定回数）に当たるため、ユーザーごとに 1 回だけ
 * ログインして storageState を使い回す。テストごとに別コンテキスト（別 Cookie ジャー）で開く。
 */
const storageStates = new Map<string, Awaited<ReturnType<BrowserContext['storageState']>>>()

/** 指定ユーザーとして、ログイン済みの新しいコンテキストのページを開く。 */
async function openAs(browser: Browser, email: string): Promise<Page> {
  const cached = storageStates.get(email)
  if (cached) {
    const context = await browser.newContext({ storageState: cached })
    return context.newPage()
  }
  const context = await browser.newContext()
  const page = await context.newPage()
  await loginViaApi(page, { email, password: PASSWORD }, { apiBaseUrl: API })
  storageStates.set(email, await context.storageState())
  return page
}

/**
 * 一覧に出ているアルバムが、期待したタイトルちょうどであることを確かめる（描画を待ってから件数を比べる）。
 * 空の確認は呼び出し側で空表示（「アルバムがありません」）の出現を待つこと。
 */
async function expectAlbums(page: Page, expected: string[]) {
  for (const title of expected) {
    await expect(page.getByRole('heading', { level: 3, name: title })).toBeVisible()
  }
  await expect(page.locator('h3', { hasText: 'e2e2357' })).toHaveCount(expected.length)
}

/** 初回の管理者には「メンバーの権限を初期設定」の案内が出る（本件と無関係の導線）。出たら「あとで決める」で閉じる。 */
async function dismissInitialGuide(page: Page) {
  const later = page.getByRole('button', { name: 'あとで決める' })
  await later
    .waitFor({ state: 'visible', timeout: 4_000 })
    .then(() => later.click())
    // eslint-disable-next-line no-restricted-syntax -- 案内が出ない場合（2 回目以降・非管理者）を許容する任意待ち。
    .catch(() => undefined)
}

/**
 * 画面の導線だけでチームのギャラリーへ移る: ヘッダーの「チーム」メニューでチーム名を選ぶ → そのチームのダッシュボード →
 * 「連絡・共有」の中の「ギャラリー」リンク。URL と一覧取得（200・対象チームの teamId）まで確かめる。
 */
async function switchTeamViaUi(page: Page, team: { id: number; slug: string; name: string }) {
  await page.getByRole('button', { name: 'チーム' }).first().click()
  await page.getByRole('menu').getByText(team.name).first().click()
  await expect(page).toHaveURL(new RegExp(`/teams/${team.slug}$`))
  await dismissInitialGuide(page)
  const galleryLink = page.locator(`a[href="/teams/${team.slug}/gallery"]`)
  if (!(await galleryLink.isVisible())) await page.getByText('連絡・共有').first().click()
  const listRes = page.waitForResponse(
    (r) =>
      r.url().includes('/api/v1/gallery/albums?') &&
      r.url().includes(`teamId=${team.id}`) &&
      r.request().method() === 'GET',
  )
  await galleryLink.click()
  await expect(page).toHaveURL(new RegExp(`/teams/${team.slug}/gallery$`))
  expect((await listRes).status()).toBe(200)
}

async function openGallery(page: Page, path: string) {
  await page.goto(path)
  await waitForHydration(page)
  await expect(page.getByRole('heading', { name: 'ギャラリー' }).first()).toBeVisible()
  await dismissInitialGuide(page)
}

test.beforeAll(async () => {
  api = await pwRequest.newContext({ baseURL: API })
  for (const email of Object.values(U)) tokens[email] = await login(email)

  // 前提データ: チーム1・組織1 は可視性の異なるアルバム、チーム2 は 1 件、組織4 は 0 件のまま
  await createAlbum(U.admin, { teamId: TEAM1.id }, T.t1All, 'ALL_MEMBERS')
  await createAlbum(U.admin, { teamId: TEAM1.id }, T.t1Sup, 'SUPPORTERS_AND_ABOVE')
  await createAlbum(U.admin, { teamId: TEAM1.id }, T.t1Adm, 'ADMIN_ONLY')
  await createAlbum(U.team2Admin, { teamId: TEAM2.id }, T.t2All, 'ALL_MEMBERS')
  await createAlbum(U.admin, { organizationId: ORG1.id }, T.o1All, 'ALL_MEMBERS')
  await createAlbum(U.admin, { organizationId: ORG1.id }, T.o1Adm, 'ADMIN_ONLY')

  // 組織1 の MEMBER（招待で参加）。チーム切替の確認用に、チーム2 の ADMIN をチーム1 の MEMBER にもする
  await joinByInvite('organizations', ORG1.slug, U.admin, U.orgMember)
  await joinByInvite('teams', TEAM1.slug, U.admin, U.team2Admin)
})

test.afterAll(async () => {
  // 1 件の後始末が失敗しても残りは最後まで実行し、失敗はまとめて報告する（応答は必ず検証する）
  const failures: string[] = []
  const cleanup = async (label: string, run: () => Promise<{ status(): number }>) => {
    try {
      const status = (await run()).status()
      if (![200, 204].includes(status)) failures.push(`${label}: ${status}`)
    } catch (e) {
      failures.push(`${label}: ${String(e)}`)
    }
  }
  for (const a of createdAlbums) {
    await cleanup(`アルバム ${a.id} の削除`, () =>
      api.delete(`/api/v1/gallery/albums/${a.id}`, { headers: auth(a.owner) }),
    )
  }
  for (const inv of issuedInvites) {
    await cleanup(`招待トークン ${inv.id} の失効`, () =>
      api.delete(`/api/v1/${inv.kind}/${inv.slug}/invite-tokens/${inv.id}`, {
        headers: auth(inv.owner),
      }),
    )
  }
  for (const m of joinedMemberships) {
    try {
      // 参加の要求が失敗しても所属だけ成立していることがある（配置の失敗は参加を取り消さない）。今回増えた所属だけ消す。
      if (!(await isMember(m.kind, m.slug, m.owner, m.userId))) continue
    } catch (e) {
      failures.push(`${m.kind}/${m.slug} の所属確認: ${String(e)}`)
      continue
    }
    await cleanup(`${m.kind}/${m.slug} のメンバー削除`, () =>
      api.delete(`/api/v1/${m.kind}/${m.slug}/members/${m.userId}`, { headers: auth(m.owner) }),
    )
  }
  await api.dispose()
  expect(failures, '後始末に失敗した項目').toEqual([])
})

test.describe('チームのギャラリー: 見えてよい範囲だけが一覧に出る', () => {
  const cases: { name: string; user: string; expected: string[] }[] = [
    { name: '管理者は 3 件すべて', user: U.admin, expected: [T.t1All, T.t1Sup, T.t1Adm] },
    {
      name: 'サポーターは全員向け＋サポーター以上の 2 件',
      user: U.supporter,
      expected: [T.t1All, T.t1Sup],
    },
    {
      name: 'メンバーは全員向け＋サポーター以上の 2 件（管理者のみは見えない）',
      user: U.member,
      expected: [T.t1All, T.t1Sup],
    },
  ]
  for (const c of cases) {
    test(`${c.name}（URL 直打ち）`, async ({ browser }) => {
      const page = await openAs(browser, c.user)
      const listRes = page.waitForResponse(
        (r) => r.url().includes('/api/v1/gallery/albums?') && r.request().method() === 'GET',
      )
      await openGallery(page, `/teams/${TEAM1.slug}/gallery`)
      // 一覧の取得が 400 でなく成功し、数値 ID の teamId だけを送っている
      const res = await listRes
      expect(res.status()).toBe(200)
      expect(new URL(res.url()).searchParams.get('teamId')).toBe(String(TEAM1.id))
      expect(new URL(res.url()).searchParams.get('organizationId')).toBeNull()
      await expectAlbums(page, c.expected)
      await expect(page.getByTestId('gallery-load-error')).toHaveCount(0)
      await page.context().close()
    })
  }

  for (const [label, user] of [
    ['部外者', U.outsider],
    ['他テナント（組織5 の管理者）', U.org5Admin],
  ] as const) {
    test(`${label} にはチーム1 のアルバムが 1 件も出ない（URL 直打ち）`, async ({ browser }) => {
      const page = await openAs(browser, user)
      await openGallery(page, `/teams/${TEAM1.slug}/gallery`)
      await expect(page.getByText('アルバムがありません')).toBeVisible()
      // 他のスコープのタイトルが DOM のどこにも出ていない
      await expect(page.getByText(`e2e2357`)).toHaveCount(0)
      await page.context().close()
    })
  }
})

test.describe('組織のギャラリー: 見えてよい範囲だけが一覧に出る', () => {
  const cases: { name: string; user: string; expected: string[] }[] = [
    { name: '管理者は 2 件', user: U.admin, expected: [T.o1All, T.o1Adm] },
    { name: 'メンバーは全員向けの 1 件', user: U.orgMember, expected: [T.o1All] },
  ]
  for (const c of cases) {
    test(`${c.name}（URL 直打ち）`, async ({ browser }) => {
      const page = await openAs(browser, c.user)
      const listRes = page.waitForResponse(
        (r) => r.url().includes('/api/v1/gallery/albums?') && r.request().method() === 'GET',
      )
      await openGallery(page, `/organizations/${ORG1.slug}/gallery`)
      const res = await listRes
      expect(res.status()).toBe(200)
      expect(new URL(res.url()).searchParams.get('organizationId')).toBe(String(ORG1.id))
      expect(new URL(res.url()).searchParams.get('teamId')).toBeNull()
      await expectAlbums(page, c.expected)
      await expect(page.getByTestId('gallery-load-error')).toHaveCount(0)
      await page.context().close()
    })
  }

  for (const [label, user] of [
    ['部外者', U.outsider],
    ['他テナント（組織4 の管理者）', U.org4Admin],
  ] as const) {
    test(`${label} には組織1 のアルバムが 1 件も出ない（URL 直打ち）`, async ({ browser }) => {
      const page = await openAs(browser, user)
      await openGallery(page, `/organizations/${ORG1.slug}/gallery`)
      await expect(page.getByText('アルバムがありません')).toBeVisible()
      await expect(page.getByText('e2e2357')).toHaveCount(0)
      await page.context().close()
    })
  }
})

test.describe('切替・0 件', () => {
  test('チームを切り替えると、一覧がそのチームのものに切り替わる（ヘッダーのチームメニューとダッシュボードの導線）', async ({
    browser,
  }) => {
    // team2Admin はチーム2 の ADMIN・チーム1 の MEMBER
    const page = await openAs(browser, U.team2Admin)
    await openGallery(page, `/teams/${TEAM1.slug}/gallery`)
    await expectAlbums(page, [T.t1All, T.t1Sup])

    // 画面の導線でチーム2 へ: チーム2 の一覧に切り替わり、チーム1 のアルバムは消える
    await switchTeamViaUi(page, TEAM2)
    await expectAlbums(page, [T.t2All])
    await expect(page.getByText(T.t1All)).toHaveCount(0)

    // 同じ導線でチーム1 へ戻る
    await switchTeamViaUi(page, TEAM1)
    await expectAlbums(page, [T.t1All, T.t1Sup])
    await expect(page.getByText(T.t2All)).toHaveCount(0)
    await page.context().close()
  })

  test('アルバムが 0 件の組織は、エラーではなく空表示になる', async ({ browser }) => {
    const page = await openAs(browser, U.org4Admin)
    const listRes = page.waitForResponse(
      (r) => r.url().includes('/api/v1/gallery/albums?') && r.request().method() === 'GET',
    )
    await openGallery(page, `/organizations/${ORG4.slug}/gallery`)
    // 画面より先に、取得が成功（200）し、データが空であることを確かめる
    const res = await listRes
    expect(res.status()).toBe(200)
    expect(new URL(res.url()).searchParams.get('organizationId')).toBe(String(ORG4.id))
    expect(new URL(res.url()).searchParams.get('teamId')).toBeNull()
    expect(((await res.json()) as { data: unknown[] }).data).toEqual([])
    await expect(page.getByText('アルバムがありません')).toBeVisible()
    await expect(page.getByTestId('gallery-load-error')).toHaveCount(0)
    await page.context().close()
  })
})
