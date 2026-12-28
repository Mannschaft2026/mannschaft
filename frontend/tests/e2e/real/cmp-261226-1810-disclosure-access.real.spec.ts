import { createHash } from 'node:crypto'
import { test, expect, type Browser, type BrowserContext, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

/**
 * 実機E2E: CMP-261226-1810 重要事項説明書の閲覧を、組織の管理者・副管理者に限る（/property-disclosure）。
 *
 * モックなし。実 BE・実 FE・実ブラウザ・実際の保存先（S3 互換）で次を確かめる。
 *   - 管理者・副管理者は画面で、様式選択→下書き作成→編集→PDF 出力→出力履歴→ダウンロードまで通り、PDF のバイトが取れる
 *   - 一般会員・MANAGE_FILES を持つ会員・サポーター・部外者・別組織の管理者・運営は、3画面を URL 直打ちしても
 *     権限が無い旨だけで、重要事項説明書の API を1度も呼ばない。API は実在・不在の番号とも同じ 403 COMMON_002
 *   - 管理者が別組織の番号を指すと、不在の番号と状態・コード・文言まで同じ応答になる
 *   - 出力されたファイルは、会員・サポーターに共有フォルダ・ファイル詳細・版の一覧・横断検索のどれでも見えない
 *   - MANAGE_FILES を持つ会員は、出力ファイルの改名・可視ロールの引き下げ・版の追加・削除を断られる（普通のファイルは従来どおり）
 *   - 権限を確かめる通信が途切れたときは「権限なし」ではなく再試行の画面になり、再試行で開ける
 *     （通信断は page.route の abort で起こす。応答は作らない）
 *
 * 前提データは API で RUN 付きに作る。共有 DB への直接 DML は行わない。
 *   組織A（公開）: e2e-user（ADMIN）、e2e-dummy-2（DEPUTY_ADMIN）、e2e-dummy-3（MEMBER）、
 *                 e2e-dummy-4（MEMBER。権限グループで MANAGE_FILES）、e2e-dummy-5（SUPPORTER）
 *   組織B（公開）: e2e-outsider（ADMIN。組織A とは無関係）
 *   どちらにも属さない: e2e-dummy-6（部外者）、e2e-operator（SYSTEM_ADMIN）
 * 後始末: 下書き・様式・権限グループ・組織を消す（自分が作った分だけ）。出力履歴は削除 API が無く、出力ファイルとその入ったフォルダは
 *         削除 API が 404 STORAGE_005 で断る（保存先の台帳に登録されていない。既存の別の不具合）ため残る。
 *
 * 前提: BE の FEATURE_EXTENDED_SCOPE_ENABLED を開けておく（閉じていると対象の画面と API が 403 になる）。
 *       BE に S3 互換の保存先（MANNSCHAFT_R2_*）をつないでおく（docker-compose の storage プロファイルなど）。
 * 実行（cd frontend）: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-261226-1810-disclosure-access.real.spec.ts -c playwright-real.config.ts --project chromium-real --no-deps --trace off
 */
const API = process.env.API_BASE_URL ?? 'http://localhost:8080'
const PASSWORD = 'TestPass2026!'
const RUN = Date.now().toString(36)
/** 存在しない番号。 */
const MISSING = 999_999_999
/** 出力ファイル名と横断検索の手がかりになる組織名。 */
const ORG_NAME = `DS1810a-${RUN}`
const FORM = { property_name: `物件-${RUN}`, address: '東京都千代田区1-1', construction_year: '2001-04-01' }

// 実ログインで認証を作るため storageState には依存しない
test.use({ storageState: { cookies: [], origins: [] } })
test.setTimeout(180_000)

const ACCOUNTS = {
  admin: 'e2e-user@test.mannschaft.local',
  deputy: 'e2e-dummy-2@test.mannschaft.local',
  member: 'e2e-dummy-3@test.mannschaft.local',
  fileMember: 'e2e-dummy-4@test.mannschaft.local',
  supporter: 'e2e-dummy-5@test.mannschaft.local',
  outsider: 'e2e-dummy-6@test.mannschaft.local',
  otherAdmin: 'e2e-outsider@test.mannschaft.local',
  operator: 'e2e-operator@test.mannschaft.local',
}
type Who = keyof typeof ACCOUNTS
type Method = 'get' | 'post' | 'put' | 'patch' | 'delete'
interface Session { ctx: BrowserContext, page: Page, token: string, userId: number }
interface Draft { id: number, title: string, status: string, version: number }
interface Exported { exportId: number, sharedFileId: number, sha256: string, downloadUrl: string }
interface World {
  slug: string
  id: number
  /** 番号の比較に使う下書き・出力履歴・独自の様式。 */
  draft: Draft
  exported: Exported
  customTemplateId: number
}

const DENIED = [
  ['member', '一般会員'],
  ['fileMember', 'MANAGE_FILES を持つ会員'],
  ['supporter', 'サポーター'],
  ['outsider', '部外者'],
  ['otherAdmin', '別組織の管理者'],
  ['operator', '運営（SYSTEM_ADMIN）'],
] as const satisfies readonly (readonly [Who, string])[]

const sessions = {} as Record<Who, Session>

async function openSession(browser: Browser, who: Who): Promise<Session> {
  const ctx = await browser.newContext({ locale: 'ja-JP', timezoneId: 'Asia/Tokyo' })
  const page = await ctx.newPage()
  // 429（email+IP で1分10回）は待って再試行
  for (let i = 0; ; i++) {
    try {
      await loginViaApi(page, { email: ACCOUNTS[who], password: PASSWORD }, { apiBaseUrl: API })
      break
    }
    catch (e) {
      if (i >= 4 || !String(e).includes('429')) throw e
      await page.waitForTimeout(15_000)
    }
  }
  const token = (await ctx.cookies()).find(c => c.name === 'access_token')?.value
  if (!token) throw new Error(`access_token Cookie が無い: ${who}`)
  const me = await page.request.get(`${API}/api/v1/users/me`)
  return { ctx, page, token, userId: (await me.json()).data.id as number }
}

interface Reply<T> { status: number, data: T, code: string | undefined, message: string | undefined, text: string }
async function api<T>(who: Who, method: Method, path: string, data?: unknown): Promise<Reply<T>> {
  const { page, token } = sessions[who]
  const res = await page.request[method](`${API}/api/v1${path}`, {
    headers: { Authorization: `Bearer ${token}` },
    ...(data === undefined ? {} : { data }),
  })
  const text = await res.text()
  let body: { data?: T, error?: { code?: string, message?: string } } = {}
  try { body = JSON.parse(text) }
  catch { /* 本文なし */ }
  return { status: res.status(), data: body.data as T, code: body.error?.code, message: body.error?.message, text }
}
async function ok<T>(status: number, ...args: Parameters<typeof api>): Promise<T> {
  const res = await api<T>(...args)
  expect(res.status, `${args[0]} ${args[1]} ${args[2]}: ${res.text}`).toBe(status)
  return res.data
}

test.beforeAll(async ({ browser }) => {
  for (const who of Object.keys(ACCOUNTS) as Who[]) sessions[who] = await openSession(browser, who)
})
test.afterAll(async () => {
  for (const s of Object.values(sessions)) await s?.ctx.close()
})

test.describe.serial('CMP-261226-1810 重要事項説明書の閲覧範囲', () => {
  const worlds: Partial<Record<'a' | 'b', Partial<World> & Pick<World, 'slug' | 'id'>>> = {}
  const world = (key: 'a' | 'b') => worlds[key] as World
  const scope = (key: 'a' | 'b' = 'a') => `/organizations/${worlds[key]!.id}`
  let systemTemplateId = 0
  let folderId = 0
  let permissionGroupId = 0

  const screens = (organization: string | number) => [
    `/property-disclosure?organizationId=${organization}`,
    `/property-disclosure/${world('a').draft.id}?organizationId=${organization}`,
    `/property-disclosure/exports?organizationId=${organization}`,
  ]

  /** 番号を1つ取る操作の全部。kind は番号の種類。 */
  const operations = (key: 'a' | 'b'): { name: string, kind: 'draft' | 'export' | 'template', call: (who: Who, id: number) => Promise<Reply<unknown>> }[] => {
    const base = scope(key)
    const op = (method: Method, path: (id: number) => string, body?: (id: number) => unknown) =>
      (who: Who, id: number) => api(who, method, path(id), body?.(id))
    const custom = { code: `DS1810_${RUN.toUpperCase()}`, name: '更新', version: '2.0', formSchema: { sections: [] }, versionLock: 0 }
    return [
      { name: '下書きの詳細', kind: 'draft', call: op('get', id => `${base}/disclosure-drafts/${id}`) },
      { name: '下書きの更新', kind: 'draft', call: op('put', id => `${base}/disclosure-drafts/${id}`, () => ({ title: '改題', version: 0 })) },
      { name: '自動引用', kind: 'draft', call: op('post', id => `${base}/disclosure-drafts/${id}/refresh-auto-fill`) },
      { name: 'PDF 出力', kind: 'draft', call: op('post', id => `${base}/disclosure-drafts/${id}/export?format=pdf`) },
      { name: '下書きの削除', kind: 'draft', call: op('delete', id => `${base}/disclosure-drafts/${id}`) },
      { name: '出力履歴の詳細', kind: 'export', call: op('get', id => `${base}/disclosure-exports/${id}`) },
      { name: 'ダウンロード', kind: 'export', call: op('get', id => `${base}/disclosure-exports/${id}/download`) },
      { name: '期限の延長', kind: 'export', call: op('patch', id => `${base}/disclosure-exports/${id}/extend-expiry`, () => ({ newExpiresAt: new Date(Date.now() + 180 * 86_400_000).toISOString().slice(0, 19) })) },
      { name: '回覧の開始', kind: 'export', call: op('post', id => `${base}/disclosure-exports/${id}/circulation`, () => ({ recipientUserIds: [sessions.deputy.userId], circulationMode: 'SIMULTANEOUS' })) },
      { name: '様式の詳細', kind: 'template', call: op('get', id => `/disclosure-templates/${id}?organizationId=${worlds[key]!.id}`) },
      { name: '様式の更新', kind: 'template', call: op('put', id => `${base}/disclosure-templates/${id}`, () => custom) },
      { name: '様式の削除', kind: 'template', call: op('delete', id => `${base}/disclosure-templates/${id}`) },
      { name: '下書きの作成', kind: 'template', call: op('post', () => `${base}/disclosure-drafts`, id => ({ templateId: id, title: '新規' })) },
    ]
  }
  const targetOf = (key: 'a' | 'b', kind: 'draft' | 'export' | 'template') => ({
    draft: world(key).draft.id, export: world(key).exported.exportId, template: world(key).customTemplateId,
  })[kind]

  /** 組織A の下書き・出力履歴・様式の現状（書き込みが断られて何も変わらないことの確認用）。 */
  async function disclosureState() {
    const paths = [`${scope()}/disclosure-drafts?size=50`, `${scope()}/disclosure-exports?size=50`, `/disclosure-templates?organizationId=${world('a').id}`]
    return Promise.all(paths.map(path => ok<unknown>(200, 'admin', 'get', path)))
  }
  async function fileState(fileId: number) {
    return [await ok(200, 'admin', 'get', `/files/${fileId}`), await ok(200, 'admin', 'get', `/files/${fileId}/versions`)]
  }

  /** 重要事項説明書の API への要求を集める。 */
  function recordDisclosureRequests(page: Page): string[] {
    const requested: string[] = []
    page.on('request', (r) => {
      if (/\/disclosure-(templates|drafts|exports)(\/|$)/.test(new URL(r.url()).pathname)) requested.push(`${r.method()} ${r.url()}`)
    })
    return requested
  }
  async function open(page: Page, path: string) {
    await page.goto(path, { waitUntil: 'domcontentloaded' })
    await waitForHydration(page)
  }

  /** 作って保存して PDF に出力する（番号の比較や共有フォルダの確認の前提。API で行う）。 */
  async function buildExport(key: 'a' | 'b', who: Who) {
    const draft = await ok<Draft>(201, who, 'post', `${scope(key)}/disclosure-drafts`, { templateId: systemTemplateId, title: `前提-${key}-${RUN}` })
    await ok(200, who, 'put', `${scope(key)}/disclosure-drafts/${draft.id}`, { title: draft.title, version: draft.version, formData: FORM })
    worlds[key]!.exported = await ok<Exported>(201, who, 'post', `${scope(key)}/disclosure-drafts/${draft.id}/export?format=pdf`)
    // 編集できる状態の下書きを、番号の比較用に別に置く
    worlds[key]!.draft = await ok<Draft>(201, who, 'post', `${scope(key)}/disclosure-drafts`, { templateId: systemTemplateId, title: `比較用-${key}-${RUN}` })
    worlds[key]!.customTemplateId = (await ok<{ id: number }>(201, who, 'post', `${scope(key)}/disclosure-templates`, {
      code: `DS1810_${RUN.toUpperCase()}_${key.toUpperCase()}`, name: `独自の様式-${key}-${RUN}`, version: '1.0',
      formSchema: { sections: [{ id: 'basic', title: '基本', fields: [{ id: 'property_name', label: '物件名', type: 'TEXT' }] }] },
      effectiveFrom: '2024-04-01',
    })).id
  }

  /** 会員が共有フォルダへ普通のファイルを上げる（保存先への PUT も実際に行う）。 */
  async function upload(who: Who, name: string): Promise<{ fileKey: string, fileSize: number, contentType: string }> {
    const body = Buffer.from(`%PDF-1.4 ${name}`)
    const contentType = 'application/pdf'
    const signed = await ok<{ uploadUrl: string, fileKey: string }>(200, who, 'post', '/files/presign-upload', { folderId, fileName: name, contentType, fileSize: body.length })
    const put = await sessions[who].page.request.put(signed.uploadUrl, { headers: { 'Content-Type': contentType }, data: body })
    expect(put.status(), '保存先への PUT').toBe(200)
    return { fileKey: signed.fileKey, fileSize: body.length, contentType }
  }

  test.beforeAll(async () => {
    for (const [key, who, name] of [['a', 'admin', ORG_NAME], ['b', 'otherAdmin', `DS1810b-${RUN}`]] as const) {
      const created = await ok<{ slug: string, numericId: number }>(201, who, 'post', '/organizations', {
        name, slug: `ds-${key}-${RUN}`, visibility: 'PUBLIC', orgType: 'COMMUNITY',
      })
      worlds[key] = { slug: created.slug, id: created.numericId }
    }
    const base = `/organizations/${worlds.a!.slug}`
    for (const who of ['member', 'fileMember', 'deputy'] as const) {
      const invite = await ok<{ token: string }>(201, 'admin', 'post', `${base}/invite-tokens`, { roleId: 4, maxUses: 1, expiresIn: '1d' })
      await ok(200, who, 'post', `/invite/${invite.token}/join`)
    }
    await ok(200, 'admin', 'patch', `${base}/members/${sessions.deputy.userId}/role`, { roleId: 3 }) // 3 = DEPUTY_ADMIN
    await ok(200, 'admin', 'patch', base, { supporterEnabled: true, version: 0 })
    await ok(200, 'admin', 'put', `${base}/supporter-settings`, { autoApprove: true })
    expect((await ok<{ status: string }>(201, 'supporter', 'post', `${base}/follow`)).status).toBe('APPROVED')
    permissionGroupId = (await ok<{ id: number }>(201, 'admin', 'post', `${base}/permission-groups`, {
      name: `ファイル係-${RUN}`, targetRole: 'MEMBER', permissionIds: [7], // 7 = MANAGE_FILES
    })).id
    await ok(200, 'admin', 'put', `${base}/members/${sessions.fileMember.userId}/permission-groups`, { groupIds: [permissionGroupId] })

    // 前提のロールを確かめる（ここが違うと、以降の 403 が別の理由で通ってしまう）
    for (const [who, role, managesFiles] of [
      ['admin', 'ADMIN'], ['deputy', 'DEPUTY_ADMIN'], ['member', 'MEMBER', false], ['fileMember', 'MEMBER', true],
      ['supporter', 'SUPPORTER'], ['outsider', null], ['otherAdmin', null],
    ] as const satisfies readonly (readonly [Who, string | null, boolean?])[]) {
      const mine = await ok<{ roleName?: string | null, permissions: string[] }>(200, who, 'get', `${base}/me/permissions`)
      expect(mine.roleName ?? null, `${who} の前提ロール`).toBe(role)
      if (managesFiles !== undefined) expect(mine.permissions.includes('MANAGE_FILES'), `${who} の MANAGE_FILES`).toBe(managesFiles)
    }

    const templates = await ok<{ id: number, code: string }[]>(200, 'admin', 'get', `/disclosure-templates?organizationId=${worlds.a!.id}`)
    systemTemplateId = templates.find(t => t.code === 'MLIT_STANDARD_2024')!.id
    await buildExport('a', 'admin')
    await buildExport('b', 'otherAdmin')
    folderId = (await ok<{ id: number, name: string }[]>(200, 'admin', 'get', `${scope()}/folders`)).find(f => f.name === 'disclosure-exports')!.id
  })

  test.afterAll(async () => {
    const failed: string[] = []
    const clean = async (what: string, who: Who, path: string) => {
      const res = await api(who, 'delete', path)
      if (res.status >= 300) failed.push(`${what}: ${res.status} ${res.text}`)
    }
    for (const [key, who] of [['a', 'admin'], ['b', 'otherAdmin']] as const) {
      const w = worlds[key]
      if (!w) continue
      for (const draft of (await api<Draft[]>(who, 'get', `${scope(key)}/disclosure-drafts?size=50`)).data ?? []) {
        await clean(`下書き（${draft.title}）`, who, `${scope(key)}/disclosure-drafts/${draft.id}`)
      }
      if (w.customTemplateId) await clean('様式', who, `${scope(key)}/disclosure-templates/${w.customTemplateId}`)
      if (key === 'a') {
        for (const member of ['member', 'fileMember', 'deputy'] as const) await clean(`脱退（${member}）`, member, `/organizations/${w.slug}/me`)
        await clean('サポーターの解除', 'supporter', `/organizations/${w.slug}/follow`)
        if (permissionGroupId) await clean('権限グループ', who, `/organizations/${w.slug}/permission-groups/${permissionGroupId}`)
      }
      await clean(`組織${key}`, who, `/organizations/${w.slug}`)
    }
    expect(failed, '後始末の失敗').toEqual([])
  })

  for (const [who, role, by] of [['admin', '管理者', 'id'], ['deputy', '副管理者', 'slug']] as const) {
    test(`${role}は様式選択から PDF のダウンロードまで画面で通せる（組織は${by === 'id' ? '数値' : 'slug'}で指定）`, async () => {
      const { page, ctx } = sessions[who]
      const org = world('a')[by]
      const title = `${role}の下書き-${RUN}`
      /** 操作で開いた署名つき URL（別タブ）から実際のバイトを取る。 */
      async function bytesOpenedBy(action: () => Promise<void>): Promise<Buffer> {
        const opened = ctx.waitForEvent('request', { predicate: r => r.url().includes('X-Amz-Signature='), timeout: 60_000 })
        await action()
        const res = await ctx.request.get((await opened).url())
        expect(res.status(), 'ダウンロード URL').toBe(200)
        return res.body()
      }
      const sha256 = (bytes: Buffer) => createHash('sha256').update(bytes).digest('hex')

      await open(page, `/property-disclosure?organizationId=${org}`)
      await expect(page.getByTestId('disclosure-drafts-table')).toBeVisible({ timeout: 60_000 })
      await page.getByTestId('disclosure-new-draft-btn').click()
      await page.getByTestId(`disclosure-template-${systemTemplateId}`).getByRole('button').click()
      await page.getByTestId('disclosure-new-title').fill(title)
      await page.getByTestId('disclosure-create-confirm').click()
      await expect(page).toHaveURL(new RegExp(`/property-disclosure/\\d+\\?organizationId=${org}$`), { timeout: 60_000 })
      const draftId = Number(new URL(page.url()).pathname.split('/').pop())

      const field = (id: string) => page.getByTestId(`disclosure-field-${id}`).locator('input').first()
      await field('property_name').fill(FORM.property_name)
      await field('address').fill(FORM.address)
      await field('construction_year').fill(FORM.construction_year)
      await field('construction_year').press('Tab')
      const saved = page.waitForResponse(r => r.request().method() === 'PUT' && r.url().endsWith(`/disclosure-drafts/${draftId}`))
      await page.getByTestId('disclosure-save-btn').click()
      expect((await saved).status()).toBe(200)
      expect(await ok(200, who, 'get', `${scope()}/disclosure-drafts/${draftId}`)).toMatchObject({ title, status: 'DRAFT', formData: FORM })

      const exporting = page.waitForResponse(r => r.request().method() === 'POST' && r.url().includes(`/disclosure-drafts/${draftId}/export`), { timeout: 60_000 })
      const pdf = await bytesOpenedBy(() => page.getByTestId('disclosure-export-button').getByRole('button').first().click())
      const exportRes = await exporting
      expect(exportRes.status()).toBe(201)
      const exported = (await exportRes.json()).data as Exported
      expect(pdf.subarray(0, 5).toString()).toBe('%PDF-')
      expect(sha256(pdf)).toBe(exported.sha256)
      await expect(page.getByTestId('disclosure-locked-banner')).toBeVisible()

      // 一覧へ戻り、出力履歴からもう一度ダウンロードする
      await page.getByRole('button', { name: '一覧に戻る' }).click()
      await page.getByTestId('disclosure-exports-link').click()
      await expect(page).toHaveURL(new RegExp(`/property-disclosure/exports\\?organizationId=${org}$`))
      const button = page.getByTestId(`disclosure-download-${exported.exportId}`)
      await expect(button).toBeVisible({ timeout: 60_000 })
      expect(sha256(await bytesOpenedBy(() => button.click()))).toBe(exported.sha256)
      // 期限の延長は管理者だけに出る
      await expect(page.getByTestId(`disclosure-extend-expiry-${exported.exportId}`)).toHaveCount(who === 'admin' ? 1 : 0)
    })
  }

  for (const [who, role] of DENIED) {
    test(`${role}は3画面を URL 直打ちしても権限が無い旨だけで、重要事項説明書の API を呼ばない`, async () => {
      const page = await sessions[who].ctx.newPage()
      const requested = recordDisclosureRequests(page)
      for (const path of [...screens(world('a').id), ...screens(world('a').slug)]) {
        await open(page, path)
        await expect(page.getByTestId('disclosure-access-denied'), path).toContainText('この画面をご利用いただけません', { timeout: 60_000 })
        await page.waitForTimeout(1_000) // 遅れて読み込みが始まらないことも見る
        for (const testId of ['disclosure-access-error', 'disclosure-new-draft-btn', 'disclosure-exports-link', 'disclosure-save-btn',
          'disclosure-export-button', 'disclosure-drafts-table', 'disclosure-exports-table']) {
          await expect(page.getByTestId(testId), `${path} ${testId}`).toHaveCount(0)
        }
        await expect(page.getByText(`比較用-a-${RUN}`), path).toHaveCount(0)
        await expect(page.getByRole('button', { name: '一覧に戻る' }), path).toHaveCount(0)
      }
      expect(requested).toEqual([])
      await page.close()
    })

    test(`${role}の API は実在・不在の番号とも同じ403になり、何も変わらない`, async () => {
      const before = await disclosureState()
      const replies: Record<string, Pick<Reply<unknown>, 'status' | 'code' | 'message'>> = {}
      const record = (name: string, res: Reply<unknown>) => { replies[name] = { status: res.status, code: res.code, message: res.message } }
      for (const path of [`${scope()}/disclosure-drafts`, `${scope()}/disclosure-exports`, `/disclosure-templates?organizationId=${world('a').id}`]) {
        record(path, await api(who, 'get', path))
      }
      for (const { name, kind, call } of operations('a')) {
        record(`${name}（実在）`, await call(who, targetOf('a', kind)))
        record(`${name}（不在）`, await call(who, MISSING))
      }
      const forbidden = { status: 403, code: 'COMMON_002', message: 'この操作を行う権限がありません' }
      expect(replies).toEqual(Object.fromEntries(Object.keys(replies).map(name => [name, forbidden])))
      expect(await disclosureState()).toEqual(before)
    })
  }

  test('管理者・副管理者が別組織の番号を指すと、不在の番号と状態・コード・文言まで同じになる', async () => {
    for (const who of ['admin', 'deputy'] as const) {
      for (const { name, kind, call } of operations('a')) {
        const [others, missing] = [await call(who, targetOf('b', kind)), await call(who, MISSING)]
        expect(others.status, `${who} ${name}: ${others.text}`).toBe(404)
        expect([others.status, others.text], `${who} ${name}`).toEqual([missing.status, missing.text])
      }
    }
    // 組織B 側には何も起きていない
    expect(await ok(200, 'otherAdmin', 'get', `${scope('b')}/disclosure-drafts/${world('b').draft.id}`)).toMatchObject({ title: `比較用-b-${RUN}`, status: 'DRAFT' })
    await ok(200, 'otherAdmin', 'get', `/disclosure-templates/${world('b').customTemplateId}?organizationId=${world('b').id}`)
  })

  /** 共有ファイル・横断検索での見え方。 */
  async function visibility(who: Who, fileId: number) {
    const detail = await ok<{ fileCount: number, files: { id: number }[] }>(200, who, 'get', `/files/folders/${folderId}`)
    const search = await sessions[who].page.request.get(`${API}/api/v1/search?type=FILE&q=${encodeURIComponent(ORG_NAME)}`, { headers: { Authorization: `Bearer ${sessions[who].token}` } })
    expect(search.status()).toBe(200)
    const hits = (await search.json()).data as { results: { id: number }[], typeCounts: Record<string, number> }
    const status = async (path: string) => {
      const res = await api(who, 'get', path)
      return res.status < 300 ? `${res.status}` : `${res.status} ${res.code}`
    }
    return {
      folder: detail.files.some(f => f.id === fileId),
      file: await status(`/files/${fileId}`),
      versions: await status(`/files/${fileId}/versions`),
      search: hits.results.some(h => h.id === fileId),
    }
  }

  test('出力されたファイルは、会員・サポーターに共有フォルダ・ファイル詳細・版の一覧・横断検索で見えない', async () => {
    const { sharedFileId } = world('a').exported
    for (const who of ['member', 'fileMember', 'supporter'] as const) {
      expect(await visibility(who, sharedFileId), who).toEqual({ folder: false, file: '403 COMMON_002', versions: '403 COMMON_002', search: false })
      expect((await ok<{ fileCount: number }>(200, who, 'get', `/files/folders/${folderId}`)).fileCount, `${who} 件数`).toBe(0)
      expect([(await api(who, 'get', `/files/${sharedFileId}/download-url`)).status, await ok(200, who, 'get', `/files?folderId=${folderId}`)], who).toEqual([403, []])

      // 画面: 組織の共有フォルダと横断検索
      const { page } = sessions[who]
      await open(page, `/organizations/${world('a').slug}/files`)
      await page.getByRole('button', { name: /disclosure-exports/ }).click({ timeout: 60_000 })
      await expect(page.locator('.pi-folder-open')).toBeVisible({ timeout: 60_000 })
      await expect(page.getByText('重要事項説明書(参考)')).toHaveCount(0)
      await open(page, `/search?q=${encodeURIComponent(ORG_NAME)}`)
      await expect(page.getByTestId('global-search-results')).toBeVisible({ timeout: 60_000 }) // 組織そのものは当たる
      await expect(page.getByText('重要事項説明書(参考)')).toHaveCount(0)
    }
  })

  test('出力されたファイルは、管理者には共有フォルダ・ファイル詳細・版の一覧・横断検索で見える', async () => {
    const { sharedFileId } = world('a').exported
    expect(await visibility('admin', sharedFileId)).toEqual({ folder: true, file: '200', versions: '200', search: true })
    const { page } = sessions.admin
    await open(page, `/organizations/${world('a').slug}/files`)
    await page.getByRole('button', { name: /disclosure-exports/ }).click({ timeout: 60_000 })
    await expect(page.getByText('重要事項説明書(参考)').first()).toBeVisible({ timeout: 60_000 })
  })

  test('MANAGE_FILES を持つ会員は、出力ファイルの改名・可視ロールの引き下げ・版の追加・削除を断られ、何も変わらない', async () => {
    const { sharedFileId } = world('a').exported
    const before = await fileState(sharedFileId)
    expect(before[0]).toMatchObject({ minVisibleRole: 'ADMINS_AND_ABOVE' })
    const version = await upload('fileMember', `差し替え-${RUN}.pdf`)
    const path = `/files/${sharedFileId}`
    for (const [name, method, target, body] of [
      ['可視ロールの引き下げ', 'patch', path, { minVisibleRole: 'SUPPORTERS_AND_ABOVE' }],
      ['改名', 'patch', path, { name: '改名.pdf' }],
      ['版の追加', 'post', `${path}/versions`, version],
      ['削除', 'delete', path, undefined],
    ] as const) {
      const res = await api('fileMember', method, target, body)
      expect([res.status, res.code], `${name}: ${res.text}`).toEqual([403, 'COMMON_002'])
    }
    expect(await fileState(sharedFileId)).toEqual(before)
  })

  test('MANAGE_FILES を持つ会員は、普通のファイルなら従来どおり改名・版の追加・削除ができる', async () => {
    const name = `普通の資料-${RUN}.pdf`
    const { id } = await ok<{ id: number }>(201, 'fileMember', 'post', '/files', { folderId, name, ...await upload('fileMember', name) })
    // 同じフォルダで、普通のファイルだけが会員に見える
    const listed = await ok<{ files: { id: number }[] }>(200, 'fileMember', 'get', `/files/folders/${folderId}`)
    expect(listed.files.map(f => f.id)).toEqual([id])

    const renamed = `改名した資料-${RUN}.pdf`
    await ok(200, 'fileMember', 'patch', `/files/${id}`, { name: renamed })
    expect(await ok(200, 'fileMember', 'get', `/files/${id}`)).toMatchObject({ name: renamed })
    await ok(201, 'fileMember', 'post', `/files/${id}/versions`, await upload('fileMember', name))
    expect(await ok<unknown[]>(200, 'fileMember', 'get', `/files/${id}/versions`)).toHaveLength(2)
    await ok(204, 'fileMember', 'delete', `/files/${id}`)
    expect((await api('fileMember', 'get', `/files/${id}`)).status).toBe(404)
  })

  for (const [target, pattern] of [
    ['権限の API', '**/api/v1/organizations/*/me/permissions'],
    ['所属組織の API', /\/api\/v1\/me\/organizations(\?|$)/],
  ] as const) {
    test(`${target} と通信できないときは「権限なし」ではなく再試行の画面になり、再試行で開ける`, async () => {
      const page = await sessions.admin.ctx.newPage()
      const requested = recordDisclosureRequests(page)
      for (const [path, opened] of [
        [screens(world('a').id)[0]!, 'disclosure-drafts-table'],
        [screens(world('a').id)[1]!, 'disclosure-edit-title'],
        [screens(world('a').id)[2]!, 'disclosure-exports-table'],
      ] as const) {
        requested.length = 0
        await page.route(pattern, route => route.abort('connectionfailed'))
        await open(page, path)
        await expect(page.getByTestId('disclosure-access-error'), path).toBeVisible({ timeout: 60_000 })
        await expect(page.getByTestId('disclosure-access-denied'), path).toHaveCount(0)
        expect(requested, path).toEqual([])

        await page.unroute(pattern)
        await page.getByTestId('disclosure-access-error-retry').click()
        await expect(page.getByTestId(opened), path).toBeVisible({ timeout: 60_000 })
        await expect(page.getByTestId('disclosure-access-error'), path).toHaveCount(0)
      }
      await page.close()
    })
  }

  test('未ログインはログイン画面へ送られ、API は401になる', async ({ browser }) => {
    const ctx = await browser.newContext({ locale: 'ja-JP' })
    try {
      const page = await ctx.newPage()
      const requested = recordDisclosureRequests(page)
      for (const path of screens(world('a').id)) {
        await page.goto(path, { waitUntil: 'domcontentloaded' })
        await expect(page).toHaveURL(/\/login/, { timeout: 60_000 })
      }
      expect(requested).toEqual([])
      for (const path of [`${scope()}/disclosure-drafts`, `${scope()}/disclosure-exports/${world('a').exported.exportId}/download`, `/disclosure-templates?organizationId=${world('a').id}`]) {
        expect((await ctx.request.get(`${API}/api/v1${path}`)).status(), path).toBe(401)
      }
    }
    finally {
      await ctx.close()
    }
  })
})
