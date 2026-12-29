/**
 * CMP-261226-1807 インシデントの確認と、物件履歴パッケージの自動作成 — 実機 E2E
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を画面から確かめる。
 *   - 一般メンバーが画面から報告し、管理者が解決まで進め、報告者が「確認済み」にすると、パッケージが1件だけできる
 *     （件名は & で200字を超えて伸びるものと普通のもの。説明にも & を含む）
 *   - 同じインシデントのパッケージが2件ある場合も「確認済み」にでき、増えない
 *   - 組織でも同じ
 *   - 自動作成されたパッケージは管理者の画面に出る。一般メンバーの一覧と、部外者の一覧・詳細の直打ちには出ない
 *
 * API を使うのは、ログイン・前提（既存パッケージ2件・公開フラグ）・件数の確認・後始末だけ。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-261226-1807-incident-confirm-package.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test, type Browser, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { BE, OPERATOR, PASSWORD, TEAM_ADMIN, messages, open } from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] }, actionTimeout: 30_000 })
test.setTimeout(600_000)

const MEMBER = 'e2e-user@test.mannschaft.local'
const OUTSIDER = 'e2e-outsider@test.mannschaft.local'
const m = messages('ja', 'incident')
const [common, list, form, detail] = [m.page!, m.list!, m.form!, m.detail!]

type Scope = { id: number; slug: string; role: string }
type Kind = 'teams' | 'organizations'
type Pkg = { id: number; title: string }

const named = (page: Page, name: string) => page.getByRole('button', { name, exact: true })
const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })

async function login(browser: Browser, email: string): Promise<Page> {
  const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
  const page = await context.newPage()
  await loginViaApi(page, { email, password: PASSWORD }, { apiBaseUrl: BE })
  return page
}

async function adminScope(page: Page, kind: Kind): Promise<Scope> {
  const res = await page.request.get(`${BE}/api/v1/me/${kind}`)
  expect(res.ok()).toBe(true)
  const scope = ((await res.json()) as { data: Scope[] }).data.find((s) => s.role === 'ADMIN')
  expect(scope, `ADMIN を務める ${kind}`).toBeDefined()
  return scope!
}

const packagesUrl = (kind: Kind, scope: Scope) => `${BE}/api/v1/${kind}/${scope.id}/property-history`
/** パッケージの一覧（管理者として）。件数の確認と後始末に使う。 */
async function packages(admin: Page, kind: Kind, scope: Scope): Promise<Pkg[]> {
  const res = await admin.request.get(`${packagesUrl(kind, scope)}?workType=INCIDENT&size=100`)
  expect(res.ok(), 'パッケージの一覧').toBe(true)
  return ((await res.json()) as { data: Pkg[] }).data
}

/** 画面から報告し、インシデント ID を返す。 */
async function report(page: Page, kind: Kind, scope: Scope, title: string, description: string): Promise<number> {
  const dialog = page.getByRole('dialog')
  await open(page, `/${kind}/${scope.slug}/incidents`, 'ja')
  await named(page, list.report!).click()
  await dialog.getByPlaceholder(form.title_placeholder!, { exact: true }).fill(title)
  await dialog.getByPlaceholder(form.description_placeholder!, { exact: true }).fill(description)
  await dialog.getByRole('button', { name: list.report!, exact: true }).click()
  await toast(page, form.reported!)
  await page.getByRole('button').filter({ hasText: title }).click()
  await page.waitForURL(/[?&]incidentId=\d+/)
  return Number(new URL(page.url()).searchParams.get('incidentId'))
}

/** 画面から状態を変え、PATCH の応答と画面の表示を確かめる。 */
async function changeStatus(page: Page, to: string) {
  const dialog = page.getByRole('dialog')
  await named(page, detail.change_status!).click()
  await dialog.locator('.p-select').click()
  await page.getByRole('option', { name: to, exact: true }).click()
  const [patch] = await Promise.all([
    page.waitForResponse((r) => r.request().method() === 'PATCH' && /\/incidents\/\d+\/status$/.test(r.url())),
    dialog.getByRole('button', { name: detail.change!, exact: true }).click(),
  ])
  expect(patch.status(), `${to} への変更`).toBe(200)
  await expect(dialog).toHaveCount(0)
  await expect(page.getByTestId('incident-status')).toHaveText(to)
}

async function resolveByAdmin(admin: Page, path: string) {
  await open(admin, path, 'ja')
  for (const to of [common.status_acknowledged!, common.status_in_progress!, common.status_resolved!]) {
    await changeStatus(admin, to)
  }
}

/** 開き直しても確認済みで、状態履歴にも残っていること。 */
async function expectConfirmed(page: Page, path: string) {
  await open(page, path, 'ja')
  await expect(page.getByTestId('incident-status')).toHaveText(common.status_confirmed!)
  await expect(page.getByTestId('incident-status-history')).toContainText(common.status_confirmed!)
}

test.beforeAll(async ({ browser }) => {
  const page = await login(browser, OPERATOR)
  const res = await page.request.put(`${BE}/api/v1/system-admin/feature-flags/FEATURE_EXTENDED_SCOPE_ENABLED`, {
    data: { isEnabled: true },
  })
  expect(res.ok(), `物件履歴の公開フラグ: ${res.status()} ${await res.text()}`).toBe(true)
  await page.context().close()
})

for (const { kind, reporterEmail, name, title, description, stored } of [
  {
    kind: 'teams' as Kind, reporterEmail: MEMBER, name: '件名が & で200字を超えて伸びる',
    title: (id: string) => `${id} ${'漏'.repeat(196 - id.length - 1)}&&&`,
    description: '1行目 A & B <調整中>\n2行目',
    stored: /…$/,
  },
  {
    kind: 'teams' as Kind, reporterEmail: MEMBER, name: '普通の件名',
    title: (id: string) => `${id} 廊下の照明が切れている`, description: '', stored: /廊下の照明が切れている$/,
  },
  {
    kind: 'organizations' as Kind, reporterEmail: TEAM_ADMIN, name: '件名が & で200字を超えて伸びる',
    title: (id: string) => `${id} ${'&'.repeat(60)}`, description: 'A & B', stored: /…$/,
  },
]) {
  test(`${kind}: ${name}: 報告者が確認済みにすると、パッケージが1件できる`, async ({ browser }) => {
    const admin = await login(browser, TEAM_ADMIN)
    const reporter = await login(browser, reporterEmail)
    const scope = await adminScope(admin, kind)
    const id = `cp${Date.now()}`
    let incidentId = 0
    try {
      incidentId = await report(reporter, kind, scope, title(id), description)
      const path = `/${kind}/${scope.slug}/incidents?incidentId=${incidentId}`
      await resolveByAdmin(admin, path)
      await open(reporter, path, 'ja')
      await changeStatus(reporter, common.status_confirmed!)
      await expectConfirmed(reporter, path)

      const created = (await packages(admin, kind, scope)).filter((p) => p.title.startsWith(id))
      expect(created).toHaveLength(1)
      expect(created[0]!.title).toMatch(stored)
      expect(created[0]!.title.length).toBeLessThanOrEqual(200)

      // 管理者は物件履歴の画面で見られる
      await open(admin, `/property-history?scope=${kind}&scopeId=${scope.id}`, 'ja')
      const card = admin.getByTestId(`property-package-card-${created[0]!.id}`)
      await expect(card).toBeVisible()
      await admin.screenshot({ path: test.info().outputPath('list.png'), fullPage: true })
      await card.click()
      await expect(admin.getByRole('heading', { level: 2 }).filter({ hasText: id })).toBeVisible()
      await admin.screenshot({ path: test.info().outputPath('detail.png'), fullPage: true })
      const detailUrl = admin.url()

      // 一般メンバーには一覧に出ず、部外者には一覧にも詳細の直打ちにも出ない（一般メンバーの詳細の直打ちは CMP-261228-0832 が直るまで見えてしまうため、ここでは確かめない）
      for (const email of [MEMBER, OUTSIDER]) {
        const other = await login(browser, email)
        const listUrl = `/property-history?scope=${kind}&scopeId=${scope.id}`
        for (const url of email === MEMBER ? [listUrl] : [listUrl, detailUrl]) {
          const [api] = await Promise.all([
            other.waitForResponse((r) => r.request().method() === 'GET' && /\/property-history(\/\d+)?(\?|$)/.test(r.url())
              && r.url().startsWith(BE), { timeout: 120_000 }),
            open(other, url, 'ja'),
          ])
          test.info().annotations.push({ type: `${email} ${new URL(url, 'http://x').pathname}`, description: String(api.status()) })
          await other.waitForLoadState('networkidle')
          await expect(other.getByText(id)).toHaveCount(0)
          await other.screenshot({ path: test.info().outputPath(`denied-${email.split('@')[0]}-${url === detailUrl ? 'detail' : 'list'}.png`) })
        }
        await other.context().close()
      }
    } finally {
      for (const p of (await packages(admin, kind, scope)).filter((x) => x.title.startsWith(id))) {
        expect((await admin.request.delete(`${packagesUrl(kind, scope)}/${p.id}`)).ok(), `後始末: package ${p.id}`).toBe(true)
      }
      if (incidentId) {
        const res = await admin.request.delete(`${BE}/api/v1/incidents/${incidentId}`)
        expect(res.ok(), `後始末: incident ${incidentId}`).toBe(true)
      }
      await admin.context().close()
      await reporter.context().close()
    }
  })
}

test('teams: 同じインシデントのパッケージが2件あっても確認済みにでき、増えない', async ({ browser }) => {
  const admin = await login(browser, TEAM_ADMIN)
  const reporter = await login(browser, MEMBER)
  const scope = await adminScope(admin, 'teams')
  const id = `dup${Date.now()}`
  let incidentId = 0
  try {
    incidentId = await report(reporter, 'teams', scope, `${id} 二重`, '')
    const path = `/teams/${scope.slug}/incidents?incidentId=${incidentId}`
    await resolveByAdmin(admin, path)
    for (const n of [1, 2]) {
      const res = await admin.request.post(packagesUrl('teams', scope), {
        data: { workType: 'INCIDENT', title: `${id} 手動${n}`, incidentId, incidentDate: '2026-12-01',
          visibility: 'ADMINS_ONLY', isDisclosable: true, version: 0 },
      })
      expect(res.status(), `前提のパッケージ${n}: ${await res.text()}`).toBe(201)
    }
    await open(reporter, path, 'ja')
    await changeStatus(reporter, common.status_confirmed!)
    await expectConfirmed(reporter, path)
    const after = (await packages(admin, 'teams', scope)).filter((p) => p.title.startsWith(id))
    expect(after.map((p) => p.title).sort()).toEqual([`${id} 手動1`, `${id} 手動2`])
  } finally {
    for (const p of (await packages(admin, 'teams', scope)).filter((x) => x.title.startsWith(id))) {
      expect((await admin.request.delete(`${packagesUrl('teams', scope)}/${p.id}`)).ok(), `後始末: package ${p.id}`).toBe(true)
    }
    if (incidentId) {
      expect((await admin.request.delete(`${BE}/api/v1/incidents/${incidentId}`)).ok(), `後始末: incident ${incidentId}`).toBe(true)
    }
    await admin.context().close()
    await reporter.context().close()
  }
})
