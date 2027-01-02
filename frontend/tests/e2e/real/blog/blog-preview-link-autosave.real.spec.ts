import { expect, test, type APIResponse, type Browser, type Page, type Response } from '@playwright/test'
import { loginViaApi } from '../../fixtures/auth'
import { waitForHydration } from '../../helpers/wait'

/**
 * CMP-261230-1201: ブログ編集画面でプレビュー用リンクを発行・無効化した後も、自動保存が止まらないこと。
 *
 * モックなし。自動保存は画面の実際のタイマー（30 秒間隔）を待つ。
 */
test.use({ storageState: { cookies: [], origins: [] } })

const API = process.env.API_BASE_URL ?? 'http://localhost:8080'
const PASSWORD = process.env.TEST_USER_PASSWORD ?? 'TestPass2026!'
const OWNER = process.env.TEST_USER_EMAIL ?? 'e2e-user@test.mannschaft.local'
const OUTSIDER = 'e2e-outsider@test.mannschaft.local'
const SYSTEM_ADMIN = process.env.TEST_ADMIN_EMAIL ?? 'e2e-admin@test.mannschaft.local'
const AUTO_SAVE_TIMEOUT = 45_000

interface EditablePost {
  id: number
  version: number
  body: string
}

async function openAs(browser: Browser, email: string): Promise<Page> {
  const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
  const page = await context.newPage()
  await loginViaApi(page, { email, password: PASSWORD }, { apiBaseUrl: API })
  return page
}

async function createDraft(page: Page, body: string): Promise<number> {
  const res = await page.request.post(`${API}/api/v1/blog/posts`, {
    data: { title: `cmp1201-${Date.now()}`, body, visibility: 'PRIVATE', postType: 'BLOG' },
  })
  expect(res.status(), await res.text()).toBe(201)
  return ((await res.json()) as { data: { id: number } }).data.id
}

/** 現在の本文と version を、他者の更新と同じ自動保存 API の応答に頼らず記事の取得で確かめる。 */
async function readPost(page: Page, id: number): Promise<EditablePost> {
  const res: APIResponse = await page.request.get(`${API}/api/v1/blog/posts/${id}/edit-source`)
  expect(res.status(), await res.text()).toBe(200)
  const data = ((await res.json()) as {
    data: { id: number, body?: string, content?: { body?: string }, audit?: { version?: number } }
  }).data
  return { id, version: data.audit?.version ?? -1, body: data.content?.body ?? data.body ?? '' }
}

function nextAutoSave(page: Page): Promise<Response> {
  return page.waitForResponse(
    (r) => r.url().includes('/auto-save') && r.request().method() === 'PATCH',
    { timeout: AUTO_SAVE_TIMEOUT },
  )
}

function previewTokenResponse(page: Page, method: 'POST' | 'DELETE'): Promise<Response> {
  return page.waitForResponse(
    (r) => r.url().endsWith('/preview-token') && r.request().method() === method,
  )
}

async function openEditor(page: Page, id: number) {
  await page.goto(`/blog/posts/${id}/edit`, { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  await expect(page.getByTestId('blog-preview-panel')).toBeVisible()
}

/** 本文を書き換え、次の自動保存が成功して DB に残ることを確かめる。 */
async function typeAndExpectAutoSaved(page: Page, id: number, text: string) {
  const saved = nextAutoSave(page)
  await page.locator('textarea').first().fill(text)
  const res = await saved
  expect(res.status(), `自動保存: ${text}`).toBe(200)
  await expect(page.getByTestId('blog-version-conflict')).toHaveCount(0)
  expect((await readPost(page, id)).body).toBe(text)
}

test('発行・再発行・無効化・リンクなしの無効化の後も、自動保存と保存が続く', async ({ browser }) => {
  test.setTimeout(420_000)
  const page = await openAs(browser, OWNER)
  const id = await createDraft(page, 'はじめ')
  try {
    await openEditor(page, id)

    for (const label of ['発行の後', '再発行の後']) {
      const issued = previewTokenResponse(page, 'POST')
      await page.getByTestId('blog-preview-issue').click()
      const issuedRes = await issued
      expect(issuedRes.status()).toBe(200)
      expect(issuedRes.headers()['cache-control']).toContain('no-store')
      await expect(page.getByTestId('blog-preview-url')).toBeVisible()
      await typeAndExpectAutoSaved(page, id, label)
    }

    // 発行したリンクは、ログインしていない人が最新の下書きを読める
    const url = await page.getByTestId('blog-preview-url').inputValue()
    const guestContext = await browser.newContext({ storageState: { cookies: [], origins: [] } })
    const guest = await guestContext.newPage()
    await guest.goto(new URL(url).pathname, { waitUntil: 'domcontentloaded' })
    await expect(guest.getByText('再発行の後')).toBeVisible()

    for (const label of ['無効化の後', 'リンクなしの無効化の後']) {
      const revoked = previewTokenResponse(page, 'DELETE')
      await page.getByTestId('blog-preview-revoke').click()
      expect((await revoked).status()).toBe(200)
      await expect(page.getByTestId('blog-preview-link-area')).toHaveCount(0)
      await typeAndExpectAutoSaved(page, id, label)
    }

    await guest.reload({ waitUntil: 'domcontentloaded' })
    await waitForHydration(guest)
    await expect(guest.getByText('再発行の後')).toHaveCount(0)
    await guestContext.close()

    // 発行の直後に手動で保存しても競合しない
    const issued = previewTokenResponse(page, 'POST')
    await page.getByTestId('blog-preview-issue').click()
    await issued
    await page.locator('textarea').first().fill('手動保存')
    const put = page.waitForResponse((r) => r.request().method() === 'PUT' && r.url().includes(`/blog/posts/${id}`))
    await page.keyboard.press('Control+s')
    expect((await put).status()).toBe(200)
    expect((await readPost(page, id)).body).toBe('手動保存')
    await expect(page.getByTestId('blog-version-conflict')).toHaveCount(0)
  } finally {
    await page.request.delete(`${API}/api/v1/blog/posts/${id}`)
    await page.context().close()
  }
})

for (const action of ['issue', 'revoke'] as const) {
  test(`別の画面で更新された後の${action === 'issue' ? '発行' : '無効化'}は競合を知らせ、相手の本文を上書きしない`, async ({ browser }) => {
    test.setTimeout(180_000)
    const page = await openAs(browser, OWNER)
    const id = await createDraft(page, 'はじめ')
    try {
      await openEditor(page, id)
      const before = await readPost(page, id)
      const other = await page.request.patch(`${API}/api/v1/blog/posts/${id}/auto-save`, {
        data: { title: '別の画面', body: '別の画面の本文', version: before.version },
      })
      expect(other.status(), await other.text()).toBe(200)

      await page.getByTestId(`blog-preview-${action}`).click()
      await expect(page.getByTestId('blog-version-conflict')).toBeVisible()

      const sent: string[] = []
      page.on('request', (r) => {
        if (r.url().includes('/auto-save')) sent.push(r.method())
      })
      await page.locator('textarea').first().fill('古い画面の本文')
      await page.waitForTimeout(35_000)
      expect(sent, '競合中は自動保存を送らない').toEqual([])
      expect((await readPost(page, id)).body).toBe('別の画面の本文')
    } finally {
      await page.request.delete(`${API}/api/v1/blog/posts/${id}`)
      await page.context().close()
    }
  })
}

test('部外者と SYSTEM_ADMIN は、URL 直打ちでも API でも発行・無効化できない', async ({ browser }) => {
  test.setTimeout(180_000)
  const owner = await openAs(browser, OWNER)
  const id = await createDraft(owner, '秘密の下書き')
  try {
    const before = await readPost(owner, id)
    for (const email of [OUTSIDER, SYSTEM_ADMIN]) {
      const page = await openAs(browser, email)
      const url = `${API}/api/v1/blog/posts/${id}/preview-token`
      expect((await page.request.post(url)).status(), `${email} の発行`).toBe(404)
      expect((await page.request.delete(url)).status(), `${email} の無効化`).toBe(404)
      await page.goto(`/blog/posts/${id}/edit`, { waitUntil: 'domcontentloaded' })
      await waitForHydration(page)
      await expect(page.getByTestId('blog-load-error')).toBeVisible()
      await expect(page.getByTestId('blog-preview-panel')).toHaveCount(0)
      await expect(page.getByText('秘密の下書き')).toHaveCount(0)
      await page.context().close()
    }
    expect((await readPost(owner, id)).version, '拒否では version が進まない').toBe(before.version)
  } finally {
    await owner.request.delete(`${API}/api/v1/blog/posts/${id}`)
    await owner.context().close()
  }
})
