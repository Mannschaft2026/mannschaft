/**
 * 管理画面の i18n を実機で確かめる spec の共通部分（CMP-260905-2214）。
 */
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { expect, test, type Locator, type Page, type TestInfo } from '@playwright/test'
import { loginViaApi } from '../../fixtures/auth'
import { waitForHydration } from '../../helpers/wait'

export const BE = process.env.API_BASE_URL ?? 'http://localhost:8080'
export const PASSWORD = 'TestPass2026!'
export const OPERATOR = 'e2e-operator@test.mannschaft.local'
/** チーム ADMIN（SYSTEM_ADMIN ではない）。 */
export const TEAM_ADMIN = 'e2e-dummy-1@test.mannschaft.local'
export const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
export type Lang = (typeof LANGS)[number]
const LANGUAGE_OPTION: Record<Lang, string> = {
  ja: '日本語', en: 'English', zh: '中文（简体）', ko: '한국어', es: 'Español', de: 'Deutsch',
}
const KANA = /[぀-ヺー-ヿ]/
const KANA_OR_KANJI = /[぀-ヺー-ヿ一-鿿]/

type Messages = Record<string, Record<string, string>>
const load = (lang: Lang, file: string) =>
  JSON.parse(readFileSync(resolve(process.cwd(), 'app/locales', lang, file), 'utf-8')) as Record<string, Messages>
/** 名前空間1つ分の文言。最上位のキーがファイル名と違うときは root で渡す。 */
export const messages = (lang: Lang, file: string, root = file) => load(lang, `${file}.json`)[root]!
export const campaign = (lang: Lang) => (load(lang, 'common.json') as unknown as Messages).campaigns!
export const button = (lang: Lang) => (load(lang, 'common.json') as unknown as Messages).button!

export async function open(page: Page, path: string, lang: Lang): Promise<void> {
  await page.goto(path, { waitUntil: 'domcontentloaded', timeout: 180_000 })
  await waitForHydration(page)
  await expect(page.locator('html')).toHaveAttribute('lang', new RegExp(`^${lang}`), { timeout: 60_000 })
}

export async function switchLanguage(page: Page, from: Lang, to: Lang): Promise<void> {
  await open(page, '/settings/language', from)
  if (from === to) return
  await page.locator('.p-select').first().click()
  await page.getByRole('option', { name: LANGUAGE_OPTION[to], exact: true }).click()
  const [put] = await Promise.all([
    page.waitForResponse((r) => r.url().endsWith('/api/v1/users/me') && r.request().method() === 'PUT'),
    page.getByRole('button', { name: button(from).save!, exact: true }).click(),
  ])
  expect(put.status()).toBeLessThan(300)
  await expect(page.locator('html')).toHaveAttribute('lang', new RegExp(`^${to}`), { timeout: 60_000 })
}

/** 一覧のうち、登録された値が入るセル（会社名・説明など）。ボタン・スイッチ・タグのある列と空の一覧の文言は含めない。 */
const DATA_CELLS = 'tbody tr:not(.p-datatable-empty-message) td:not(:has(button, input, .p-tag))'

/**
 * 画面の文言に未解決のキーが無く、ja 以外では日本語も無い（zh は漢字を使うため仮名だけを見る）。
 * DATA_CELLS の値は翻訳の対象ではないので除く。names は表の外に出る利用者名などの登録された値で、その文字列だけを除いて残りを判定する。
 */
export async function expectTranslated(page: Page, target: string | Locator, lang: Lang, names: string[] = []): Promise<void> {
  const region = typeof target === 'string' ? page.locator(target).first() : target
  const placeholders = await region
    .locator('input, textarea')
    .evaluateAll((nodes) => nodes.map((n) => n.getAttribute('placeholder') ?? ''))
  const toLines = (texts: string[]) => texts.flatMap((t) => t.split(/[\n\t]/)).map((l) => l.trim()).filter(Boolean)
  const data = new Set(toLines(await region.locator(DATA_CELLS).allInnerTexts()))
  const lines = toLines([await region.innerText(), ...placeholders]).filter((l) => !data.has(l))
    .map((l) => names.reduce((rest, name) => rest.replaceAll(name, ''), l))
  expect(lines.filter((l) => /admin_[a-z]+\.|^(button|label|campaigns)\.\w+$/.test(l))).toEqual([])
  if (lang !== 'ja') expect(lines.filter((l) => (lang === 'zh' ? KANA : KANA_OR_KANJI).test(l))).toEqual([])
}

export async function shot(page: Page, info: TestInfo, name: string): Promise<void> {
  const path = info.outputPath(`${name}.png`)
  await page.screenshot({ path })
  await info.attach(name, { path, contentType: 'image/png' })
}

/** ロール横断: SYSTEM_ADMIN 以外は URL を直接開いても入れない。titles は path → ja の見出し。 */
export function denyDirectAccess(titles: Record<string, string>): void {
  for (const [role, email] of [
    ['一般ユーザー', 'e2e-user@test.mannschaft.local'],
    ['チーム ADMIN', 'e2e-dummy-1@test.mannschaft.local'],
    ['未ログイン', null],
  ] as const) {
    test(`${role}: URL 直打ちしても入れない`, async ({ page }) => {
      if (email) await loginViaApi(page, { email, password: PASSWORD }, { apiBaseUrl: BE })
      for (const [path, title] of Object.entries(titles)) {
        await page.goto(path, { waitUntil: 'domcontentloaded', timeout: 180_000 })
        await page.waitForURL(email ? /\/dashboard/ : /\/login/, { timeout: 60_000 })
        await expect(page.getByRole('heading', { name: title, exact: true })).toHaveCount(0)
      }
    })
  }
}

type Team = { id: number; name: string; role: string }

/** ログイン中の利用者が ADMIN を務めるチーム。 */
export async function adminTeam(page: Page): Promise<Team> {
  const res = await page.request.get(`${BE}/api/v1/me/teams`)
  expect(res.ok()).toBe(true)
  const team = ((await res.json()) as { data: Team[] }).data.find((t) => t.role === 'ADMIN')
  expect(team, 'ADMIN を務めるチーム').toBeDefined()
  return team!
}

/** 以後に開く画面の選択中スコープを、このチームにする。 */
export async function selectTeam(page: Page, team: Team): Promise<void> {
  await page.addInitScript(
    (t) => localStorage.setItem('currentScope', JSON.stringify({ type: 'team', id: String(t.id), name: t.name })),
    team,
  )
}

/**
 * ロール横断: チームに属さない利用者と SYSTEM_ADMIN は、そのチームを選んで URL を直接開いても入れない。
 * titles は path → ja の見出し。api を渡すと、その API が画面から呼ばれないことも確かめる。
 * forbidden は対象チームの ID から API の path を作る関数で、渡すと直接呼んでも 403 になることを確かめる。
 */
export function denyOutsiders(
  titles: Record<string, string>,
  api?: string,
  forbidden?: (teamId: number) => string,
): void {
  test('対象チームに属さない利用者と SYSTEM_ADMIN は、チームを選んでも入れない', async ({ page, browser }) => {
    await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
    const team = await adminTeam(page)
    for (const email of ['e2e-user@test.mannschaft.local', OPERATOR]) {
      const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
      const other = await context.newPage()
      await loginViaApi(other, { email, password: PASSWORD }, { apiBaseUrl: BE })
      await selectTeam(other, team)
      const calls: string[] = []
      other.on('request', (r) => { if (api && r.url().includes(api)) calls.push(r.url()) })
      for (const [path, title] of Object.entries(titles)) {
        await other.goto(path, { waitUntil: 'domcontentloaded', timeout: 180_000 })
        // 開いた画面自身（/admin/dashboard など）に一致しないよう、転送先の pathname 全体で比べる
        await other.waitForURL((url) => /^\/(dashboard|admin)\/?$/.test(url.pathname), { timeout: 60_000 })
        await expect(other.getByRole('heading', { name: title, exact: true })).toHaveCount(0)
      }
      expect(calls).toEqual([])
      if (forbidden) expect((await other.request.get(`${BE}${forbidden(team.id)}`)).status(), email).toBe(403)
      await context.close()
    }
  })
}

export async function loginAsOperator(page: Page): Promise<void> {
  await loginViaApi(page, { email: OPERATOR, password: PASSWORD }, { apiBaseUrl: BE })
}

/**
 * 先行リリースの閉鎖キーを切り替え、画面に反映されるまで待つ（専用の BE・DB でだけ使う）。
 * FE は閉鎖状態を 5 秒保持し、期限後の最初の表示では古い値を返して裏で取り直すため、空の表示を 1 回挟む。
 */
export async function setExtendedScope(page: Page, isEnabled: boolean): Promise<void> {
  const res = await page.request.put(`${BE}/api/v1/system-admin/feature-flags/FEATURE_EXTENDED_SCOPE_ENABLED`, { data: { isEnabled } })
  expect(res.ok()).toBe(true)
  await page.waitForTimeout(5_500)
  await page.request.get('/login')
  await page.waitForTimeout(1_500)
}
