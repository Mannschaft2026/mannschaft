import { expect, test, type Browser, type BrowserContext, type Page, type Response, type ViewportSize } from '@playwright/test'
import { execFileSync } from 'node:child_process'
import { appendFileSync, mkdirSync, readFileSync } from 'node:fs'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

/**
 * 実機E2E（モックなし・実 BE・実 DB・画面操作）: CMP-261229-1251 / CMP-261228-0834
 * 物件履歴の題名・説明・経緯を平文で保存し、画面・ガント・PDF・Excel に入力どおり出す。
 *
 * 前提: `backend/scripts/seed-e2e-data.js` 投入済みの専用検証 DB・BE・FE。FEATURE_EXTENDED_SCOPE_ENABLED が ON。
 *   移行前の形式の行（題名が `LEG1251 ` で始まる。チーム1と組織1）を V316 適用前の DB に入れてから V316 を適用しておく。
 *   チーム fc-u-18(id=1): ADMIN=e2e-admin / MEMBER=e2e-user / SUPPORTER=e2e-supporter
 *   チーム fc-u-15(id=2): ADMIN=e2e-dummy-6（= 他テナント） / 組織1: ADMIN=e2e-admin
 *
 * 対象操作は画面から踏む。API はログインだけに使う。DB は永続化の確認と前提データ（計画日・組織の一般/サポーター所属）に使う。
 * pdftotext と python3 を PDF / Excel の中身の抽出に使う。
 */

const API = process.env.API_BASE_URL!
const MYSQL = process.env.E2E_MYSQL_CONTAINER!
const SHOTS = process.env.SHOT_DIR ?? 'test-results/cmp-261229-1251'
const PASSWORD = 'TestPass2026!'
const mail = (name: string) => `${name}@test.mannschaft.local`
const TEAM = { scope: 'teams', id: 1, type: 'TEAM' } as const
const ORG = { scope: 'organizations', id: 1, type: 'ORGANIZATION' } as const
type Scope = typeof TEAM | typeof ORG

const RUN = `P${Date.now().toString(36)}`
const SYMBOLS = `C & D <E> "q" 'a'`
const DESCRIPTION = `1行目 A & B <tag> "q" 'a' &amp; &lt;x&gt;\n2行目 <E></E>\n\n4行目 100% \\ /`
const XSS = `<img src=x onerror=window.__xss=1> & <b>x</b>`

function sql(query: string): string[][] {
  const out = execFileSync(
    'docker',
    ['exec', '-i', MYSQL, 'mysql', '-umannschaft', '-pmannschaft', 'mannschaft', '--default-character-set=utf8mb4', '-N', '-B'],
    { encoding: 'utf8', input: query, stdio: ['pipe', 'pipe', 'pipe'] },
  )
  return out.split('\n').filter(Boolean).map((l) => l.split('\t'))
}
const text = (hex: string) => (hex === 'NULL' ? null : Buffer.from(hex, 'hex').toString('utf8'))
/** DB の題名・説明・経緯をバイトのまま読む（改行・タブも落とさない）。 */
function stored(id: number) {
  const r = sql(`select ifnull(hex(title),'NULL'), ifnull(hex(description),'NULL'), ifnull(hex(incident_narrative),'NULL') from property_work_packages where id=${id}`)[0]!
  return { title: text(r[0]!), description: text(r[1]!), narrative: text(r[2]!) }
}
const countByTitle = (title: string) =>
  Number(sql(`select count(*) from property_work_packages where title=convert(x'${Buffer.from(title).toString('hex')}' using utf8mb4)`)[0]![0])

const listUrl = (s: Scope) => `/property-history?scope=${s.scope}&scopeId=${s.id}`
const detailUrl = (s: Scope, id: number) => `/property-history/${id}?scope=${s.scope}&scopeId=${s.id}`

const states = new Map<string, Awaited<ReturnType<BrowserContext['storageState']>>>()
const serverErrors: string[] = []
const created: number[] = []

function record(line: string) {
  mkdirSync(SHOTS, { recursive: true })
  appendFileSync(`${SHOTS}/observations.log`, `${line}\n`)
}

async function openAs(browser: Browser, user: string, viewport?: ViewportSize): Promise<Page> {
  const cached = states.get(user)
  const context = await browser.newContext({
    storageState: cached ?? { cookies: [], origins: [] },
    deviceScaleFactor: 2,
    acceptDownloads: true,
    ...(viewport ? { viewport } : {}),
  })
  const page = await context.newPage()
  if (!cached) {
    await loginViaApi(page, { email: mail(user), password: PASSWORD }, { apiBaseUrl: API })
    states.set(user, await context.storageState())
  }
  watch(page, user)
  const later = page.getByRole('button', { name: 'あとで決める' })
  await page.addLocatorHandler(later, async () => { await later.click() })
  return page
}
function watch(page: Page, user: string) {
  page.on('response', (r) => {
    if (r.status() >= 500) serverErrors.push(`${r.status()} ${r.request().method()} ${r.url()}`)
  })
  page.on('console', (m) => {
    if (m.type() === 'error') record(`console[${test.info().title}][${user}] ${m.text().slice(0, 300)} @ ${m.location().url.slice(0, 160)}`)
  })
  page.on('pageerror', (e) => record(`pageerror[${test.info().title}][${user}] ${e.message.slice(0, 300)}`))
}
async function close(page: Page, user: string) {
  states.set(user, await page.context().storageState())
  await page.context().close()
}
async function visit(page: Page, path: string) {
  await page.goto(path)
  await waitForHydration(page)
}
async function shot(page: Page, name: string, fullPage = false) {
  mkdirSync(SHOTS, { recursive: true })
  await page.screenshot({ path: `${SHOTS}/${name}.png`, fullPage })
}

const dialog = (page: Page) => page.getByRole('dialog')
const field = (page: Page, label: string) =>
  dialog(page).locator('div:has(> label)').filter({ has: page.getByText(label, { exact: true }) }).locator('input, textarea')
const heading = (page: Page) => page.locator('article h2')
const descriptionBody = (page: Page) => page.locator('article h3:text-is("説明") + p')
const narrativeBody = (page: Page) => page.locator('article h3 + p').last()

async function save(page: Page, method: 'POST' | 'PUT'): Promise<Response> {
  const [res] = await Promise.all([
    page.waitForResponse((r) => r.request().method() === method && r.url().includes('/property-history')),
    dialog(page).getByRole('button', { name: '保存' }).click(),
  ])
  return res
}
async function openCreate(page: Page, scope: Scope) {
  await visit(page, listUrl(scope))
  await page.getByTestId('property-new-package-btn').click()
  await expect(dialog(page)).toBeVisible()
}
/** 画面から作成し、201 と ID を確かめる。 */
async function createViaUi(page: Page, scope: Scope, title: string, description?: string): Promise<number> {
  await openCreate(page, scope)
  await field(page, '案件名').fill(title)
  if (description !== undefined) await field(page, '説明').fill(description)
  const res = await save(page, 'POST')
  expect(res.status(), await res.text()).toBe(201)
  await expect(dialog(page)).toBeHidden()
  const id = ((await res.json()) as { data: { id: number } }).data.id
  created.push(id)
  return id
}
/** 詳細の「編集」から題名だけ変えて保存する。 */
async function editTitleViaUi(page: Page, scope: Scope, id: number, title: string) {
  await visit(page, detailUrl(scope, id))
  await page.getByTestId('property-edit-btn').click()
  await field(page, '案件名').fill(title)
  const res = await save(page, 'PUT')
  expect(res.status(), await res.text()).toBe(200)
  await expect(dialog(page)).toBeHidden()
}
function seedPackage(scope: Scope, title: string, extra: Record<string, string> = {}): number {
  const cols = Object.keys(extra)
  sql(`insert into property_work_packages
         (scope_type, scope_id, work_type, title, description, visibility, is_disclosable, status, created_by, version, created_at, updated_at${cols.map((c) => `, ${c}`).join('')})
       values ('${scope.type}', ${scope.id}, 'REPAIR', '${title}', '元の説明', 'MEMBERS_MASKED', 0, 'PLANNED', 4, 0, now(6), now(6)${cols.map((c) => `, '${extra[c]}'`).join('')})`)
  const id = Number(sql(`select id from property_work_packages where title='${title}'`)[0]![0])
  created.push(id)
  return id
}

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'default' })
test.setTimeout(180_000)

test.afterAll(() => {
  if (process.env.KEEP_DATA === '1' || created.length === 0) return
  sql(`delete from property_work_packages where id in (${created.join(',')})`)
})

for (const scope of [TEAM, ORG]) {
  test(`1-記号と改行が入力どおり(${scope.type})`, async ({ browser }) => {
    const page = await openAs(browser, 'e2e-admin')
    const title = `${RUN} ${SYMBOLS} ${scope.type}`
    const id = await createViaUi(page, scope, title, DESCRIPTION)
    expect(stored(id)).toMatchObject({ title, description: DESCRIPTION })
    await expect(page.getByTestId(`property-package-card-${id}`).locator('h3')).toHaveText(title)
    await shot(page, `1-list-${scope.type}`)

    await page.getByTestId(`property-package-card-${id}`).click()
    await expect(heading(page)).toHaveText(title)
    const body = descriptionBody(page)
    expect(await body.innerText(), '画面の改行・空行').toBe(DESCRIPTION)
    const lines = await body.evaluate((el) => el.getBoundingClientRect().height / parseFloat(getComputedStyle(el).lineHeight))
    record(`1 ${scope.type}: 説明の表示行数=${lines}`)
    expect(Math.round(lines), '4行（空行1つ）で表示').toBe(4)
    await shot(page, `1-detail-${scope.type}`)

    await page.getByTestId('property-edit-btn').click()
    await expect(field(page, '案件名')).toHaveValue(title)
    await expect(field(page, '説明')).toHaveValue(DESCRIPTION)
    await shot(page, `1-edit-${scope.type}`)
    const renamed = `${title} 改`
    await field(page, '案件名').fill(renamed)
    expect((await save(page, 'PUT')).status()).toBe(200)
    await expect(dialog(page)).toBeHidden()
    await expect(heading(page)).toHaveText(renamed)
    expect(stored(id), '題名だけ変わる').toMatchObject({ title: renamed, description: DESCRIPTION })
    await close(page, 'e2e-admin')
  })
}

test('1b-Word の段落内改行（U+000B）を貼り付けても、2行がつながらない', async ({ browser }) => {
  const page = await openAs(browser, 'e2e-admin')
  const id = await createViaUi(page, TEAM, `${RUN} 縦タブ`, '理事会決定事項\u000B（第3回）')
  expect(stored(id).description).toBe('理事会決定事項\n（第3回）')
  await page.getByTestId(`property-package-card-${id}`).click()
  expect(await descriptionBody(page).innerText()).toBe('理事会決定事項\n（第3回）')
  await close(page, 'e2e-admin')
})

test('2-& 200字の題名と & 2,001個の説明が保存でき、題名だけ直せる', async ({ browser }) => {
  const page = await openAs(browser, 'e2e-admin')
  const title = RUN + '&'.repeat(200 - RUN.length)
  const description = '&'.repeat(2001)
  const id = await createViaUi(page, TEAM, title, description)
  expect(stored(id)).toMatchObject({ title, description })
  const renamed = RUN + '改' + '&'.repeat(199 - RUN.length)
  await editTitleViaUi(page, TEAM, id, renamed)
  expect(stored(id)).toMatchObject({ title: renamed, description })
  await expect(heading(page)).toHaveText(renamed)
  await shot(page, '2-amp-saved')
  await close(page, 'e2e-admin')
})

test('3-<b></b> だけの題名は 400、<A棟> や <A棟 外壁塗装 は保存できる', async ({ browser }) => {
  test.setTimeout(420_000)
  const page = await openAs(browser, 'e2e-admin')
  for (const scope of [TEAM, ORG]) {
    await openCreate(page, scope)
    await field(page, '案件名').fill('<b></b>')
    const res = await save(page, 'POST')
    const body = await res.text()
    record(`3 ${scope.type}: <b></b> → ${res.status()} ${body.slice(0, 300)}`)
    expect(res.status()).toBe(400)
    expect(body).toContain('PROPERTY_004')
    await expect(dialog(page)).toBeVisible()
    await expect(page.getByText('保存に失敗しました').first()).toBeVisible()
    expect(countByTitle('<b></b>')).toBe(0)
    await shot(page, `3-blank-rejected-${scope.type}`)

    const id = await createViaUi(page, scope, '<A棟>')
    expect(stored(id).title).toBe('<A棟>')
    await expect(page.getByTestId(`property-package-card-${id}`).locator('h3')).toHaveText('<A棟>')
    await shot(page, `3-a-tou-${scope.type}`)

    // タグの形にならない文字列は、見える文字として画面から保存できる
    for (const [i, loose] of ['<A棟 外壁塗装', '<B1F', '</A棟>', '&nbsp;'].entries()) {
      const looseId = await createViaUi(page, scope, loose)
      expect(stored(looseId).title).toBe(loose)
      await expect(page.getByTestId(`property-package-card-${looseId}`).locator('h3')).toHaveText(loose)
      await shot(page, `3-loose${i}-${scope.type}`)
      await visit(page, detailUrl(scope, looseId))
      await expect(heading(page)).toHaveText(loose)
      record(`3 ${scope.type}: ${loose} → 201・一覧と詳細に入力どおり`)
    }

    // 更新でも同じ判定
    await visit(page, detailUrl(scope, id))
    await page.getByTestId('property-edit-btn').click()
    await field(page, '案件名').fill('<b></b>')
    expect((await save(page, 'PUT')).status()).toBe(400)
    expect(stored(id).title).toBe('<A棟>')
  }
  await close(page, 'e2e-admin')
})

test('4-インシデント確認で自動生成した長い経緯の工事は、題名を直せて経緯が全文残る', async ({ browser }) => {
  test.setTimeout(420_000)
  const admin = await openAs(browser, 'e2e-admin')
  const reporter = await openAs(browser, 'e2e-user')
  const marker = `${RUN}INC`
  const title = `${marker} 漏水 A & B <A棟> "q"`
  const head = `${marker} 経緯 A & B <E> "q" 'a' &amp; <b>x</b>\n2行目\n\n4行目\n`
  const description = head + 'あ'.repeat(6000 - head.length - 6) + '\n末尾 & <Z>'.slice(0, 6)
  expect(description.length).toBe(6000)

  const inc = (JSON.parse(readFileSync('app/locales/ja/incident.json', 'utf8')) as { incident: Record<string, Record<string, string>> }).incident
  const ja = inc.page!
  await visit(reporter, '/teams/fc-u-18/incidents')
  await reporter.getByRole('button', { name: inc.list!.report!, exact: true }).click()
  await dialog(reporter).getByPlaceholder(inc.form!.title_placeholder!, { exact: true }).fill(title)
  await dialog(reporter).getByPlaceholder(inc.form!.description_placeholder!, { exact: true }).fill(description)
  const [post] = await Promise.all([
    reporter.waitForResponse((r) => r.request().method() === 'POST' && /\/incidents$/.test(new URL(r.url()).pathname)),
    dialog(reporter).getByRole('button', { name: inc.list!.report!, exact: true }).click(),
  ])
  expect(post.status(), await post.text()).toBeLessThan(300)
  const incidentId = ((await post.json()) as { data: { id: number } }).data.id
  const incident = sql(`select hex(title), hex(description) from incidents where id=${incidentId}`)[0]!
  record(`4 incident ${incidentId}: DB title=${JSON.stringify(text(incident[0]!))} description長=${text(incident[1]!)!.length} 前後の空白を除いた入力と一致=${text(incident[1]!) === description.trim()}`)

  const path = `/teams/fc-u-18/incidents?incidentId=${incidentId}`
  const change = async (page: Page, to: string) => {
    await page.getByRole('button', { name: inc.detail!.change_status!, exact: true }).click()
    await dialog(page).locator('.p-select').click()
    await page.getByRole('option', { name: to, exact: true }).click()
    const [patch] = await Promise.all([
      page.waitForResponse((r) => r.request().method() === 'PATCH' && /\/incidents\/\d+\/status$/.test(r.url())),
      dialog(page).getByRole('button', { name: inc.detail!.change!, exact: true }).click(),
    ])
    expect(patch.status()).toBe(200)
    await expect(page.getByTestId('incident-status')).toHaveText(to)
  }
  await visit(admin, path)
  for (const k of ['status_acknowledged', 'status_in_progress', 'status_resolved']) await change(admin, ja[k]!)
  await visit(reporter, path)
  await change(reporter, ja.status_confirmed!)

  await expect.poll(() => sql(`select count(*) from property_work_packages where incident_id=${incidentId}`)[0]![0], { timeout: 30_000 }).toBe('1')
  const id = Number(sql(`select id from property_work_packages where incident_id=${incidentId}`)[0]![0])
  created.push(id)
  const before = stored(id)
  const incidentStored = { title: text(incident[0]!), description: text(incident[1]!) }
  expect(incidentStored).toEqual({ title, description: description.trim() })
  record(`4 package ${id}: title=${JSON.stringify(before.title)} 経緯長=${before.narrative?.length} インシデントと一致=${before.narrative === incidentStored.description} 説明=${JSON.stringify(before.description)}`)
  expect(before.narrative).toBe(incidentStored.description)
  expect(before.narrative!.length).toBeGreaterThan(5000)

  await visit(admin, detailUrl(TEAM, id))
  await expect(narrativeBody(admin)).toContainText(`${marker} 経緯`)
  expect(await narrativeBody(admin).innerText(), '画面の経緯').toBe(before.narrative)
  await shot(admin, '4-auto-detail')
  const renamed = `${marker} 改 ${SYMBOLS}`
  await editTitleViaUi(admin, TEAM, id, renamed)
  expect(stored(id)).toMatchObject({ title: renamed, narrative: before.narrative })
  await expect(heading(admin)).toHaveText(renamed)
  await shot(admin, '4-auto-renamed')
  await close(admin, 'e2e-admin')
  await close(reporter, 'e2e-user')
})

test('5-ガント: タグを含む題名は文字のまま出て、実マウスのクリックで詳細へ移る', async ({ browser }) => {
  const page = await openAs(browser, 'e2e-admin')
  const title = `${XSS} ${RUN}`
  const id = await createViaUi(page, TEAM, title)
  const day = (n: number) => new Date(Date.now() + n * 86_400_000).toISOString().slice(0, 10)
  sql(`update property_work_packages set planned_start_date='${day(-7)}', planned_end_date='${day(21)}' where id=${id}`)

  await visit(page, listUrl(TEAM))
  await page.getByTestId('property-view-switch').getByText('ガント', { exact: true }).click()
  const wrapper = page.locator(`.bar-wrapper[data-id="${id}"]`)
  await expect(wrapper).toBeAttached()
  await expect(wrapper.locator('.bar-label')).toHaveText(title)
  const gantt = page.getByTestId('property-gantt-view')
  expect(await gantt.locator('img, b, image').count(), 'タグが要素になっていない').toBe(0)

  // ポップアップは遷移で消えるので、書き込まれた時点の中身を控える
  await page.evaluate(() => {
    const w = window as unknown as { __popup: { text: string; imgs: number }[] }
    w.__popup = []
    const root = document.querySelector('.popup-wrapper')!
    new MutationObserver(() => w.__popup.push({ text: root.textContent ?? '', imgs: root.querySelectorAll('img, b').length }))
      .observe(root, { childList: true, subtree: true, characterData: true, attributes: true })
  })
  const bar = wrapper.locator('.bar')
  await bar.scrollIntoViewIfNeeded()
  await page.waitForTimeout(1000)
  const box = (await bar.boundingBox())!
  const view = page.viewportSize()!
  // バーの中で画面内に見えている部分の中央を押す
  const x = (Math.max(box.x, 0) + Math.min(box.x + box.width, view.width)) / 2
  const y = box.y + box.height / 2
  const hit = await page.evaluate(([px, py]) => {
    const el = document.elementFromPoint(px!, py!)
    return el ? `${el.tagName} class=${el.getAttribute('class')} 祖先=${el.closest('.bar-wrapper')?.getAttribute('data-id') ?? el.parentElement?.getAttribute('class')}` : 'なし'
  }, [x, y])
  record(`5 bar box=${JSON.stringify(box)} viewport=${JSON.stringify(view)} click=(${x},${y}) 最前面=${hit}`)
  await shot(page, '5-gantt-before-click')
  await page.mouse.click(x, y)
  await page.waitForURL(new RegExp(`/property-history/${id}`), { timeout: 15_000 })
  const popups = await page.evaluate(() => (window as unknown as { __popup: { text: string; imgs: number }[] }).__popup)
  record(`5 popup=${JSON.stringify(popups.slice(-2))}`)
  expect(popups.some((p) => p.text.includes(title)), 'ポップアップに題名が文字で出る').toBe(true)
  expect(popups.every((p) => p.imgs === 0)).toBe(true)
  await expect(heading(page)).toHaveText(title)
  expect(await page.evaluate(() => (window as unknown as { __xss?: number }).__xss)).toBeUndefined()
  await shot(page, '5-gantt-after-click')
  await close(page, 'e2e-admin')
})

const squash = (s: string) => s.replace(/\s+/g, '')
async function download(page: Page, action: () => Promise<void>, name: string): Promise<string> {
  const [file, res] = await Promise.all([
    page.waitForEvent('download', { timeout: 90_000 }),
    page.waitForResponse((r) => r.request().method() === 'POST' && r.url().includes('/export'), { timeout: 90_000 }),
    action(),
  ])
  expect(res.status()).toBe(200)
  mkdirSync(SHOTS, { recursive: true })
  const path = `${SHOTS}/${name}`
  await file.saveAs(path)
  return path
}
const pdfText = (path: string) => execFileSync('pdftotext', ['-layout', path, '-'], { encoding: 'utf8' })
/** 全シートの全セル文字列。 */
const xlsxCells = (path: string): string[] => JSON.parse(execFileSync('python3', ['-I', '-c', `
import sys, zipfile, json, xml.etree.ElementTree as ET
ns = '{http://schemas.openxmlformats.org/spreadsheetml/2006/main}'
z = zipfile.ZipFile(sys.argv[1])
shared = []
if 'xl/sharedStrings.xml' in z.namelist():
    shared = [''.join(t.text or '' for t in si.iter(ns + 't')) for si in ET.fromstring(z.read('xl/sharedStrings.xml')).findall(ns + 'si')]
out = []
for n in sorted(z.namelist()):
    if not n.startswith('xl/worksheets/sheet'): continue
    for c in ET.fromstring(z.read(n)).iter(ns + 'c'):
        v = c.find(ns + 'v')
        if c.get('t') == 's': out.append(shared[int(v.text)])
        elif c.get('t') == 'inlineStr': out.append(''.join(t.text or '' for t in c.iter(ns + 't')))
        elif v is not None: out.append(v.text)
print(json.dumps(out))
`, path], { encoding: 'utf8' }))

test('6-PDF（単票・一覧）と Excel（単票・一覧）に記号がそのまま出る', async ({ browser }) => {
  // 画面でログインする。書き出しは、メモリ上の accessToken を Authorization に付けるため、
  // 再読み込みを挟まず画面内の遷移で操作する（FE と BE が別オリジンだと、再読み込み後は Cookie が送られず 401 になる）。
  const context = await browser.newContext({ storageState: { cookies: [], origins: [] }, acceptDownloads: true })
  const page = await context.newPage()
  watch(page, 'e2e-admin(画面ログイン)')
  await visit(page, '/login')
  await page.locator('input[type="email"]').fill(mail('e2e-admin'))
  await page.locator('input[type="password"]').fill(PASSWORD)
  await page.locator('button[type="submit"]').click()
  await page.waitForURL((u) => !u.pathname.startsWith('/login'))
  await waitForHydration(page)
  const push = async (path: string) => {
    await page.evaluate((to) => (document.querySelector('#__nuxt') as unknown as { __vue_app__: { config: { globalProperties: { $router: { push: (p: string) => Promise<void> } } } } }).__vue_app__.config.globalProperties.$router.push(to), path)
    await expect(page).toHaveURL(new RegExp(path.split('?')[0]!))
  }
  const title = `${RUN} 出力 ${SYMBOLS} &amp; <b>z</b>`
  await push(listUrl(TEAM))
  await page.getByTestId('property-new-package-btn').click()
  await field(page, '案件名').fill(title)
  await field(page, '説明').fill(DESCRIPTION)
  const res = await save(page, 'POST')
  expect(res.status()).toBe(201)
  await expect(dialog(page)).toBeHidden()
  const id = ((await res.json()) as { data: { id: number } }).data.id
  created.push(id)
  const excel = async () => {
    await page.getByTestId('property-export-button').locator('button').last().click()
    await page.getByRole('menuitem', { name: 'Excelで出力' }).click()
  }

  await page.getByTestId(`property-package-card-${id}`).click()
  await expect(heading(page)).toHaveText(title)
  const single = pdfText(await download(page, () => page.getByRole('button', { name: 'PDFで出力' }).click(), '6-single.pdf'))
  record(`6 単票PDF:\n${single}`)
  expect(squash(single)).toContain(squash(title))
  for (const line of DESCRIPTION.split('\n').filter(Boolean)) expect(squash(single)).toContain(squash(line))
  const singleCells = xlsxCells(await download(page, excel, '6-single.xlsx'))
  record(`6 単票Excel: ${JSON.stringify(singleCells.filter((c) => c.includes(RUN)))}`)
  expect(singleCells).toContain(title)

  await page.getByRole('button', { name: '一覧に戻る' }).click()
  await expect(page.getByTestId(`property-package-card-${id}`)).toBeVisible()
  const list = pdfText(await download(page, () => page.getByRole('button', { name: '履歴台帳をエクスポート' }).click(), '6-list.pdf'))
  record(`6 一覧PDF（該当付近）:\n${list.split('\n').filter((l) => /出力|LEG1251|<|&/.test(l)).join('\n')}`)
  // 一覧の表はセル内で折り返すので、題名の断片ごとに確かめる
  for (const part of [RUN, '出力', 'C & D', '<E>', '"q"', "'a'", '&amp;', '<b>z</b>']) expect(squash(list), part).toContain(squash(part))
  const listCells = xlsxCells(await download(page, excel, '6-list.xlsx'))
  record(`6 一覧Excel: ${JSON.stringify(listCells.filter((c) => c.includes(RUN) || c.includes('LEG1251')))}`)
  expect(listCells).toContain(title)
  await context.close()
})

for (const viewport of [{ width: 390, height: 844 }, { width: 1280, height: 800 }]) {
  test(`7-空白なし200字の題名がはみ出さない(${viewport.width})`, async ({ browser }) => {
    const titles = {
      alnum: (RUN + 'ABCDEFGHIJ'.repeat(20)).slice(0, 200),
      amp: (RUN + '&'.repeat(200)).slice(0, 200),
    }
    const page = await openAs(browser, 'e2e-admin', viewport)
    for (const [kind, title] of Object.entries(titles)) {
      const existing = sql(`select id from property_work_packages where title='${title}' limit 1`)[0]
      const id = existing ? Number(existing[0]) : seedPackage(TEAM, title)
      for (const where of ['list', 'detail'] as const) {
        await visit(page, where === 'list' ? listUrl(TEAM) : detailUrl(TEAM, id))
        const target = where === 'list' ? page.getByTestId(`property-package-card-${id}`).locator('h3') : heading(page)
        await expect(target).toHaveText(title)
        const m = await target.evaluate((el) => {
          const r = el.getBoundingClientRect()
          return {
            left: r.left, right: r.right, height: r.height, clientWidth: el.clientWidth, scrollWidth: el.scrollWidth,
            docScroll: document.documentElement.scrollWidth, docClient: document.documentElement.clientWidth,
          }
        })
        record(`7 ${viewport.width} ${where} ${kind}: ${JSON.stringify(m)}`)
        await target.scrollIntoViewIfNeeded()
        await shot(page, `7-${viewport.width}-${where}-${kind}`)
        expect.soft(m.scrollWidth, `${where} ${kind} 要素内`).toBeLessThanOrEqual(m.clientWidth)
        expect.soft(m.right, `${where} ${kind} 右端`).toBeLessThanOrEqual(m.docClient)
        expect.soft(m.docScroll, `${where} ${kind} ページ幅`).toBeLessThanOrEqual(viewport.width)
      }
    }
    await close(page, 'e2e-admin')
  })
}

test('8-移行した既存行が一覧・詳細・編集欄で入力どおり', async ({ browser }) => {
  const page = await openAs(browser, 'e2e-admin')
  for (const [scope, title, description, narrative] of [
    [TEAM, `LEG1251 C & D <E> "q" 'a'`, 'A & B <tag> "q" &lt;入力した実体&gt; 1 2', '旧経緯 X &amp; Y <Z>'],
    [ORG, 'LEG1251 ORG <A棟> & B', 'R&D', null],
  ] as const) {
    const id = Number(sql(`select id from property_work_packages where scope_type='${scope.type}' and title like 'LEG1251%' order by id limit 1`)[0]![0])
    await visit(page, listUrl(scope))
    await expect(page.getByTestId(`property-package-card-${id}`).locator('h3')).toHaveText(title)
    await shot(page, `8-list-${scope.type}`)
    await visit(page, detailUrl(scope, id))
    await expect(heading(page)).toHaveText(title)
    // 旧形式の &nbsp; は U+00A0 へ戻る
    const nbsp = (v: string) => v.replace('1 2', '1\u00a02')
    expect(await descriptionBody(page).textContent()).toBe(nbsp(description))
    if (narrative) await expect(narrativeBody(page)).toHaveText(narrative)
    await shot(page, `8-detail-${scope.type}`)
    await page.getByTestId('property-edit-btn').click()
    await expect(field(page, '案件名')).toHaveValue(title)
    expect(await field(page, '説明').inputValue()).toBe(nbsp(description))
    await dialog(page).getByRole('button', { name: 'キャンセル' }).click()
  }
  await close(page, 'e2e-admin')
})

test.describe('9-ロール横断', () => {
  const orgRows: number[] = []
  /** seed-e2e-data.js が出力する利用者 ID（専用の使い捨て DB）。 */
  const SEED_USER_ID = { 'e2e-user': 3, 'e2e-supporter': 6 } as const
  test.beforeAll(() => {
    for (const [name, kind] of [['e2e-user', 'MEMBER'], ['e2e-supporter', 'SUPPORTER']] as const) {
      // 組織の一般・サポーターは seed に無いので、この検証の間だけ同じ利用者を組織1にも所属させる
      const userId = SEED_USER_ID[name]
      if (sql(`select count(*) from memberships where scope_type='ORGANIZATION' and scope_id=1 and user_id=${userId} and left_at is null`)[0]![0] !== '0') continue
      sql(`insert into memberships (user_id, scope_type, scope_id, role_kind, joined_at, created_at, updated_at) values (${userId}, 'ORGANIZATION', 1, '${kind}', now(), now(), now())`)
      orgRows.push(userId)
    }
    record(`9 組織1へ一時的に所属させた user_id=${orgRows.join(',')}`)
  })
  test.afterAll(() => {
    if (orgRows.length) sql(`delete from memberships where scope_type='ORGANIZATION' and scope_id=1 and user_id in (${orgRows.join(',')})`)
  })

  for (const user of ['e2e-user', 'e2e-supporter']) {
    for (const scope of [TEAM, ORG]) {
      test(`9-${user} ${scope.type}: 編集・作成できない`, async ({ browser }) => {
        const id = seedPackage(scope, `${RUN}R${user}${scope.type}`)
        const page = await openAs(browser, user)
        const got = page.waitForResponse((r) => r.request().method() === 'GET' && new RegExp(`/property-history/${id}$`).test(new URL(r.url()).pathname))
        await visit(page, detailUrl(scope, id))
        const status = (await got).status()
        await page.waitForLoadState('networkidle')
        record(`9 ${user} ${scope.type}: 詳細の直打ち GET=${status}`)
        await expect(page.getByTestId('property-edit-btn')).toHaveCount(0)
        await expect(page.getByTestId('property-delete-btn')).toHaveCount(0)
        await expect(page.getByTestId('property-status-dropdown')).toHaveCount(0)
        await shot(page, `9-detail-${user}-${scope.type}`)
        const title = `${RUN}N${user}${scope.type}`
        await openCreate(page, scope)
        await field(page, '案件名').fill(title)
        const res = await save(page, 'POST')
        record(`9 ${user} ${scope.type}: 作成 POST=${res.status()}`)
        expect(res.status()).toBe(403)
        expect(countByTitle(title)).toBe(0)
        await shot(page, `9-create-${user}-${scope.type}`)
        await close(page, user)
      })
    }
  }

  for (const scope of [TEAM, ORG]) {
    test(`9-他テナント ADMIN ${scope.type}: 読めず書けない`, async ({ browser }) => {
      const title = `${RUN}T${scope.type}`
      const id = seedPackage(scope, title)
      const page = await openAs(browser, 'e2e-dummy-6')
      const paths = [['detail', detailUrl(scope, id)], ['list', listUrl(scope)], ['cross', `/property-history/${id}?scope=teams&scopeId=2`]] as const
      for (const [name, path] of paths) {
        const got = page.waitForResponse((r) => r.request().method() === 'GET' && r.url().startsWith(API) && /\/property-history(\/\d+)?$/.test(new URL(r.url()).pathname))
        await visit(page, path)
        const status = (await got).status()
        record(`9 他テナント ${scope.type} ${name}: GET=${status}`)
        expect([403, 404]).toContain(status)
        await expect(page.getByText('読み込みに失敗しました').first()).toBeVisible()
        await expect(page.getByText(title)).toHaveCount(0)
        await expect(page.getByTestId('property-edit-btn')).toHaveCount(0)
        await shot(page, `9-other-${scope.type}-${name}`)
      }
      const forbidden = `${RUN}X${scope.type}`
      await openCreate(page, scope)
      await field(page, '案件名').fill(forbidden)
      const res = await save(page, 'POST')
      record(`9 他テナント ${scope.type}: 作成 POST=${res.status()}`)
      expect([403, 404]).toContain(res.status())
      expect(countByTitle(forbidden)).toBe(0)
      await close(page, 'e2e-dummy-6')
    })
  }

  test('9-未ログイン: 一覧・詳細の直打ちはログインへ', async ({ browser }) => {
    const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
    const page = await context.newPage()
    watch(page, 'anonymous')
    for (const path of [listUrl(TEAM), listUrl(ORG), detailUrl(TEAM, 1), detailUrl(ORG, 2)]) {
      await page.goto(path)
      await expect(page).toHaveURL(/\/login/)
      await expect(page.getByText('LEG1251')).toHaveCount(0)
    }
    await context.close()
  })
})

test('10-この実行中に 5xx が無い', () => {
  record(`10 5xx=${JSON.stringify(serverErrors)}`)
  expect(serverErrors).toEqual([])
})
