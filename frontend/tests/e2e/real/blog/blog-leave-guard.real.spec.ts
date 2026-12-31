import { expect, test, type Browser, type BrowserContext, type BrowserContextOptions, type Page } from '@playwright/test'
import { loginViaApi } from '../../fixtures/auth'
import { waitForHydration } from '../../helpers/wait'

/**
 * CMP-261231-0025: ブログ編集画面で、未保存や送信中のまま離れるときに確認が出ること。
 *
 * モックなし。ブラウザが実際に出すダイアログ（beforeunload / confirm）の種類・文言・回数を見る。
 * 通信中の状態は page.route で送信を待たせるだけで作り、応答の中身は作らない。
 * beforeunload は画面の操作（クリック・入力）が無いと出ないので、「出ない」ことを見るときも必ず一度操作する。
 */
test.use({ storageState: { cookies: [], origins: [] } })

const API = process.env.API_BASE_URL ?? 'http://localhost:8080'
const PASSWORD = process.env.TEST_USER_PASSWORD ?? 'TestPass2026!'
const OWNER = process.env.TEST_USER_EMAIL ?? 'e2e-user@test.mannschaft.local'
/** チーム 1（fc-u-18）の ADMIN */
const TEAM_ADMIN = 'e2e-admin@test.mannschaft.local'
/** 運営アカウント（SYSTEM_ADMIN。どのチーム・組織にも所属しない） */
const SYSTEM_ADMIN = 'e2e-operator@test.mannschaft.local'
const OUTSIDER = 'e2e-outsider@test.mannschaft.local'
/** チーム 1 の SUPPORTER と、他チームの ADMIN */
const SUPPORTER = 'e2e-supporter@test.mannschaft.local'
const OTHER_TEAM_ADMIN = 'e2e-dummy-6@test.mannschaft.local'

const UNSAVED = '保存されていない変更があります。このページを離れると入力内容は失われます。よろしいですか？'
const PENDING = '送信中の処理があります。このページを離れると、完了しないことや結果を受け取れないことがあります。よろしいですか？'
const AUTO_SAVE_TIMEOUT = 45_000

const PNG = {
  name: 'cmp0025.png',
  mimeType: 'image/png',
  buffer: Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==', 'base64'),
}

type Op = 'reload' | 'arrow' | 'browserBack' | 'link'
const OPS: Op[] = ['reload', 'arrow', 'browserBack', 'link']
const OP_LABEL: Record<Op, string> = { reload: '再読み込み', arrow: '画面の戻る矢印', browserBack: 'ブラウザの戻る', link: '画面内リンク' }

interface Dialogs {
  log: Array<{ type: string, message: string }>
  accept: boolean
}
interface Session {
  context: BrowserContext
  page: Page
  dialogs: Dialogs
}

const states = new Map<string, BrowserContextOptions['storageState']>()

async function openAs(browser: Browser, email: string, options: BrowserContextOptions = {}): Promise<Session> {
  // ログインには 1 分あたりの回数制限があるので、アカウントごとに 1 回だけ行って使い回す
  const cached = states.get(email)
  const context = await browser.newContext({ locale: 'ja-JP', ...options, storageState: cached ?? { cookies: [], origins: [] } })
  const page = await context.newPage()
  if (!cached) {
    await loginViaApi(page, { email, password: PASSWORD }, { apiBaseUrl: API })
    states.set(email, await context.storageState())
  }
  const dialogs: Dialogs = { log: [], accept: false }
  // 失敗の切り分け用に、ブラウザのエラーを出力へ残す
  page.on('pageerror', error => console.log(`[pageerror] ${email}: ${error.message}`))
  page.on('console', (message) => {
    if (message.type() === 'error') console.log(`[console.error] ${email}: ${message.text().slice(0, 200)}`)
  })
  page.on('dialog', async (dialog) => {
    dialogs.log.push({ type: dialog.type(), message: dialog.message() })
    if (dialogs.accept) await dialog.accept()
    else await dialog.dismiss()
  })
  return { context, page, dialogs }
}

async function createPost(page: Page, extra: Record<string, unknown> = {}): Promise<number> {
  const res = await page.request.post(`${API}/api/v1/blog/posts`, {
    data: { title: `cmp0025-${Date.now()}`, body: 'はじめ', visibility: 'PRIVATE', postType: 'BLOG', ...extra },
  })
  expect(res.status(), await res.text()).toBe(201)
  return ((await res.json()) as { data: { id: number } }).data.id
}

async function deletePost(page: Page, id: number) {
  const res = await page.request.delete(`${API}/api/v1/blog/posts/${id}`)
  expect([200, 204], `記事 ${id} の削除: ${res.status()}`).toContain(res.status())
}

const editPath = (id: number) => `/blog/posts/${id}/edit`
const onEditor = (id: number) => (url: URL) => url.pathname === editPath(id)
const bodyInput = (page: Page) => page.locator('textarea').first()
const titleInput = (page: Page) => page.getByPlaceholder('タイトルを入力してください')

async function waitEditor(page: Page) {
  await expect(page.getByTestId('blog-duplicate-button')).toBeVisible({ timeout: 90_000 })
  await expect(bodyInput(page)).toBeVisible()
}

/** 画面内の遷移で編集画面へ入る（戻る矢印・ブラウザの戻るが SPA の中の遷移になるようにする）。 */
async function openEditor(page: Page, id: number) {
  await page.goto('/blog', { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  const link = page.locator(`a[href="${editPath(id)}"]`)
  await expect(link).toBeVisible({ timeout: 90_000 })
  await link.click()
  await waitEditor(page)
}

async function openEditorByRouter(page: Page, id: number) {
  await page.goto('/blog', { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  await page.evaluate(async (path) => {
    const root = document.querySelector('#__nuxt') as unknown as {
      __vue_app__: { config: { globalProperties: { $router: { push: (to: string) => Promise<unknown> } } } }
    }
    await root.__vue_app__.config.globalProperties.$router.push(path)
  }, editPath(id))
}

async function disableAutoSave(page: Page) {
  await page.locator('#autosave-toggle').uncheck()
}

async function perform(page: Page, op: Op) {
  if (op === 'reload') await page.evaluate(() => { setTimeout(() => location.reload(), 0) })
  else if (op === 'arrow') await page.locator('button:has(.pi-arrow-left)').first().click()
  else if (op === 'browserBack') await page.evaluate(() => { setTimeout(() => history.back(), 0) })
  else {
    const mobile = (page.viewportSize()?.width ?? 1280) < 768
    await page.locator(mobile ? 'a[href="/search"]:visible' : 'a[href="/dashboard"]:visible').first().click()
  }
}

/** 離脱を試みて取り消す。確認はちょうど 1 回で、画面に残る。 */
async function expectConfirmAndStay(s: Session, id: number, op: Op, message: string) {
  s.dialogs.log = []
  s.dialogs.accept = false
  await perform(s.page, op)
  await expect.poll(() => s.dialogs.log.length, { message: `${OP_LABEL[op]}: 確認が出る`, timeout: 15_000 }).toBeGreaterThan(0)
  await s.page.waitForTimeout(1_000)
  expect(s.dialogs.log, `${OP_LABEL[op]}: 確認の種類・文言・回数`).toEqual([
    op === 'reload' ? { type: 'beforeunload', message: '' } : { type: 'confirm', message },
  ])
  await expect(s.page).toHaveURL(onEditor(id))
  console.log(`[dialog] ${OP_LABEL[op]}: ${s.dialogs.log[0]!.type} "${s.dialogs.log[0]!.message}"`)
}

/** 離脱を試みて承諾する。確認はちょうど 1 回で、離れる。 */
async function expectConfirmAndLeave(s: Session, id: number, op: Op, message: string) {
  s.dialogs.log = []
  s.dialogs.accept = true
  const loaded = op === 'reload' ? s.page.waitForEvent('load') : null
  await perform(s.page, op)
  if (loaded) {
    await loaded
    await waitForHydration(s.page)
    await waitEditor(s.page)
  }
  else await expect(s.page).not.toHaveURL(onEditor(id), { timeout: 60_000 })
  await s.page.waitForTimeout(500)
  expect(s.dialogs.log, `${OP_LABEL[op]}: 承諾時の確認`).toEqual([
    op === 'reload' ? { type: 'beforeunload', message: '' } : { type: 'confirm', message },
  ])
  s.dialogs.accept = false
}

async function expectLeaveFreely(s: Session, id: number, op: Op, label: string) {
  s.dialogs.log = []
  s.dialogs.accept = false
  const loaded = op === 'reload' ? s.page.waitForEvent('load') : null
  await perform(s.page, op)
  if (loaded) await loaded
  else await expect(s.page).not.toHaveURL(onEditor(id), { timeout: 60_000 })
  await s.page.waitForTimeout(500)
  expect(s.dialogs.log, `${label} / ${OP_LABEL[op]}: 確認は出ない`).toEqual([])
}

/** 一致するリクエストの送信を、release() まで待たせる（応答は実物のまま）。 */
async function holdRequest(page: Page, method: string, matches: (path: string) => boolean) {
  let release!: () => void
  const gate = new Promise<void>((resolve) => { release = resolve })
  const held: string[] = []
  await page.route(url => matches(url.pathname), async (route) => {
    if (route.request().method() === method) {
      held.push(route.request().url())
      await gate
    }
    await route.continue()
  })
  return { held, release }
}

/** テストの本体を、作った記事の削除と画面の後始末で包む。 */
async function withPost(
  browser: Browser,
  email: string,
  extra: Record<string, unknown>,
  body: (s: Session, id: number) => Promise<void>,
  options: BrowserContextOptions = {},
) {
  const s = await openAs(browser, email, options)
  const id = await createPost(s.page, extra)
  try {
    await body(s, id)
  }
  finally {
    await deletePost(s.page, id)
    await s.context.close()
  }
}

async function typeDraft(page: Page, text: string) {
  await disableAutoSave(page)
  await bodyInput(page).click()
  await bodyInput(page).fill(text)
}

async function selectImage(page: Page) {
  await page.locator('input[type="file"][accept="image/*"]').setInputFiles(PNG)
}

async function pressSave(page: Page, expected: number) {
  const put = page.waitForResponse(r => r.request().method() === 'PUT' && /\/blog\/posts\/\d+$/.test(new URL(r.url()).pathname))
  await page.getByRole('button', { name: '保存', exact: true }).click()
  expect((await put).status()).toBe(expected)
}

test.beforeEach(() => test.setTimeout(600_000))

test('1: 下書きの本文を書きかけて離れると確認が出て、取り消すと残り、承諾すると離れる', async ({ browser }) => {
  await withPost(browser, OWNER, {}, async (s, id) => {
    for (const op of OPS) {
      await openEditor(s.page, id)
      await typeDraft(s.page, `書きかけ-${op}`)
      await expectConfirmAndStay(s, id, op, UNSAVED)
      await expect(bodyInput(s.page)).toHaveValue(`書きかけ-${op}`)
      // 取り消した後にもう一度行っても、同じ確認が 1 回出る
      await expectConfirmAndLeave(s, id, op, UNSAVED)
      if (op === 'reload') await expect(bodyInput(s.page)).toHaveValue('はじめ')
    }
  })
})

test('2a: 開いただけでは出ない', async ({ browser }) => {
  await withPost(browser, OWNER, {}, async (s, id) => {
    for (const op of OPS) {
      await openEditor(s.page, id)
      await titleInput(s.page).click()
      await expectLeaveFreely(s, id, op, '開いただけ')
    }
  })
})

test('2b: 「保存」の成功後は出ない', async ({ browser }) => {
  await withPost(browser, OWNER, {}, async (s, id) => {
    for (const op of OPS) {
      await openEditor(s.page, id)
      await typeDraft(s.page, `保存する-${op}`)
      await pressSave(s.page, 200)
      await expectLeaveFreely(s, id, op, '保存後')
    }
  })
})

test('2c: 実際の 30 秒タイマーの自動保存が成功した後は出ない', async ({ browser }) => {
  await withPost(browser, OWNER, {}, async (s, id) => {
    for (const op of OPS) {
      await openEditor(s.page, id)
      await expect(s.page.locator('#autosave-toggle')).toBeChecked()
      const saved = s.page.waitForResponse(r => r.url().includes('/auto-save') && r.request().method() === 'PATCH', { timeout: AUTO_SAVE_TIMEOUT })
      await bodyInput(s.page).click()
      await bodyInput(s.page).fill(`自動保存-${op}`)
      expect((await saved).status()).toBe(200)
      await s.page.waitForTimeout(500)
      await expectLeaveFreely(s, id, op, '自動保存後')
    }
  })
})

test('3a: 保存の送信中は出る。完了後は出ない', async ({ browser }) => {
  await withPost(browser, OWNER, {}, async (s, id) => {
    await openEditor(s.page, id)
    const hold = await holdRequest(s.page, 'PUT', p => p.endsWith(`/blog/posts/${id}`))
    await typeDraft(s.page, '保存中')
    const put = s.page.waitForResponse(r => r.request().method() === 'PUT')
    await s.page.getByRole('button', { name: '保存', exact: true }).click()
    await expect.poll(() => hold.held.length).toBe(1)
    for (const op of OPS) await expectConfirmAndStay(s, id, op, UNSAVED)
    hold.release()
    expect((await put).status()).toBe(200)
    await s.page.waitForTimeout(500)
    await expectLeaveFreely(s, id, 'arrow', '保存の完了後')
  })
})

test('3b: 入力せずにプレビューリンクを発行している間は「送信中」の確認が出る。完了後は出ない', async ({ browser }) => {
  await withPost(browser, OWNER, {}, async (s, id) => {
    await openEditor(s.page, id)
    const hold = await holdRequest(s.page, 'POST', p => p.endsWith(`/blog/posts/${id}/preview-token`))
    const issued = s.page.waitForResponse(r => r.url().endsWith('/preview-token') && r.request().method() === 'POST')
    await s.page.getByTestId('blog-preview-issue').click()
    await expect.poll(() => hold.held.length).toBe(1)
    for (const op of OPS) await expectConfirmAndStay(s, id, op, PENDING)
    hold.release()
    expect((await issued).status()).toBe(200)
    await expect(s.page.getByTestId('blog-preview-url')).toBeVisible()
    await expectLeaveFreely(s, id, 'arrow', '発行の完了後')
    await openEditor(s.page, id)
    await titleInput(s.page).click()
    await expectLeaveFreely(s, id, 'reload', '発行の完了後')
  })
})

test('3c: 画像のアップロード中（アップロード先の発行を待たせる）は「送信中」の確認が出る', async ({ browser }) => {
  await withPost(browser, TEAM_ADMIN, { teamId: '1', visibility: 'MEMBERS_ONLY' }, async (s, id) => {
    await openEditorByRouter(s.page, id)
    await waitEditor(s.page)
    const hold = await holdRequest(s.page, 'POST', p => p.startsWith('/api/') && /upload|media|presign/.test(p))
    await titleInput(s.page).click()
    await selectImage(s.page)
    await expect.poll(() => hold.held.length).toBe(1)
    console.log(`[upload] 待たせた API: ${new URL(hold.held[0]!).pathname}`)
    for (const op of OPS) await expectConfirmAndStay(s, id, op, PENDING)
    // 送信を再開して「アップロード中」の表示が消えれば「送信中」の確認は終わる。
    // 保存先があれば本文へ挿入されて未保存の確認になり、無ければ失敗で終わって確認は出ない（成功の確認は 11）
    hold.release()
    await expect(s.page.locator('progress')).toHaveCount(0, { timeout: 90_000 })
    if ((await bodyInput(s.page).inputValue()).includes(`![${PNG.name}](`)) {
      await expectConfirmAndStay(s, id, 'arrow', UNSAVED)
    }
    else {
      await expectLeaveFreely(s, id, 'arrow', 'アップロードの終了後')
    }
  })
})

test('4: 公開範囲だけを変えて離れると出る', async ({ browser }) => {
  await withPost(browser, OWNER, {}, async (s, id) => {
    for (const op of OPS) {
      await openEditor(s.page, id)
      await disableAutoSave(s.page)
      await s.page.getByTestId('blog-visibility-select').click()
      await s.page.getByRole('option', { selected: false }).first().click()
      await expect(s.page.getByRole('option')).toHaveCount(0)
      await expectConfirmAndStay(s, id, op, UNSAVED)
      await expectConfirmAndLeave(s, id, op, UNSAVED)
    }
  })
})

test('5: 公開中の記事でも、書きかけなら出る', async ({ browser }) => {
  await withPost(browser, OWNER, {}, async (s, id) => {
    const published = await s.page.request.patch(`${API}/api/v1/blog/posts/${id}/publish`, { data: { status: 'PUBLISHED' } })
    expect(published.status(), await published.text()).toBe(200)
    for (const op of OPS) {
      await openEditor(s.page, id)
      await expect(s.page.getByTestId('blog-autosave-suspended')).toBeVisible()
      await bodyInput(s.page).click()
      await bodyInput(s.page).fill(`公開中の書きかけ-${op}`)
      await expectConfirmAndStay(s, id, op, UNSAVED)
      await expect(bodyInput(s.page)).toHaveValue(`公開中の書きかけ-${op}`)
      await expectConfirmAndLeave(s, id, op, UNSAVED)
    }
  })
})

test('6: 未保存のまま複製すると、新しい記事への遷移で確認が 1 回出る', async ({ browser }) => {
  await withPost(browser, OWNER, {}, async (s, id) => {
    const copies: number[] = []
    try {
      await openEditor(s.page, id)
      await typeDraft(s.page, '複製前の書きかけ')
      for (const accept of [false, true]) {
        s.dialogs.log = []
        s.dialogs.accept = accept
        const duplicated = s.page.waitForResponse(r => r.url().endsWith(`/blog/posts/${id}/duplicate`))
        await s.page.getByTestId('blog-duplicate-button').click()
        await s.page.getByRole('alertdialog').getByRole('button', { name: '複製' }).click()
        const res = await duplicated
        expect(res.status()).toBe(201)
        const copyId = ((await res.json()) as { data: { id: number } }).data.id
        copies.push(copyId)
        await expect.poll(() => s.dialogs.log.length).toBeGreaterThan(0)
        await s.page.waitForTimeout(1_500)
        expect(s.dialogs.log, '複製の遷移の確認').toEqual([{ type: 'confirm', message: UNSAVED }])
        if (accept) {
          await expect(s.page).toHaveURL(onEditor(copyId))
          await waitEditor(s.page)
          await expect(bodyInput(s.page)).toHaveValue('はじめ')
        }
        else {
          await expect(s.page).toHaveURL(onEditor(id))
          await expect(bodyInput(s.page)).toHaveValue('複製前の書きかけ')
        }
      }
    }
    finally {
      for (const copyId of copies) await deletePost(s.page, copyId)
    }
  })
})

test('7: 公開ボタンの成功後の自動遷移では出ない', async ({ browser }) => {
  await withPost(browser, OWNER, {}, async (s, id) => {
    await openEditor(s.page, id)
    await typeDraft(s.page, '公開する書きかけ')
    s.dialogs.log = []
    await s.page.getByTestId('blog-publish-now-button').click()
    await expect(s.page).not.toHaveURL(onEditor(id), { timeout: 60_000 })
    await s.page.waitForTimeout(1_000)
    expect(s.dialogs.log).toEqual([])
  })
})

test('8: 保存が 4xx で失敗した後に離れると出る', async ({ browser }) => {
  await withPost(browser, OWNER, {}, async (s, id) => {
    for (const op of OPS) {
      await openEditor(s.page, id)
      await disableAutoSave(s.page)
      const tooLong = 'あ'.repeat(201)
      await titleInput(s.page).fill(tooLong)
      await pressSave(s.page, 400)
      await expect(s.page.getByTestId('blog-save-failed')).toBeVisible()
      await expectConfirmAndStay(s, id, op, UNSAVED)
      await expect(titleInput(s.page)).toHaveValue(tooLong)
      await expectConfirmAndLeave(s, id, op, UNSAVED)
    }
  })
})

test('9a: チームの記事を ADMIN が書きかけると出る', async ({ browser }) => {
  await withPost(browser, TEAM_ADMIN, { teamId: '1', visibility: 'MEMBERS_ONLY' }, async (s, id) => {
    for (const op of OPS) {
      await openEditorByRouter(s.page, id)
      await waitEditor(s.page)
      await typeDraft(s.page, `チームの書きかけ-${op}`)
      await expectConfirmAndStay(s, id, op, UNSAVED)
      await expect(bodyInput(s.page)).toHaveValue(`チームの書きかけ-${op}`)
      await expectConfirmAndLeave(s, id, op, UNSAVED)
    }
  })
})

test('9b: 書けない人の URL 直打ちは編集欄が出ず、離脱の確認も出ない', async ({ browser }) => {
  await withPost(browser, TEAM_ADMIN, { teamId: '1', visibility: 'MEMBERS_ONLY', body: '秘密のチーム下書き' }, async (_, id) => {
    for (const email of [OUTSIDER, OWNER, SUPPORTER, OTHER_TEAM_ADMIN, SYSTEM_ADMIN]) {
      const s = await openAs(browser, email)
      try {
        // ブラウザの戻る・戻る矢印で同じサイトの中へ戻れるように、先に別の画面を開く
        await s.page.goto('/search', { waitUntil: 'domcontentloaded' })
        await waitForHydration(s.page)
        for (const op of OPS) {
          await s.page.goto(editPath(id), { waitUntil: 'domcontentloaded' })
          await waitForHydration(s.page)
          await expect(s.page.getByTestId('blog-load-error'), email).toBeVisible({ timeout: 60_000 })
          await expect(s.page.locator('textarea')).toHaveCount(0)
          await expect(titleInput(s.page)).toHaveCount(0)
          await expect(s.page.getByText('秘密のチーム下書き')).toHaveCount(0)
          await s.page.getByTestId('blog-load-error').click()
          await expectLeaveFreely(s, id, op, email)
        }
        console.log(`[role] ${email}: 編集欄なし・確認なし`)
      }
      finally {
        await s.context.close()
      }
    }
  })
})

test('10: 390px 幅でも、書きかけの離脱で確認が出て、取り消すと残る', async ({ browser }) => {
  await withPost(browser, OWNER, {}, async (s, id) => {
    for (const op of OPS) {
      await openEditor(s.page, id)
      await typeDraft(s.page, `スマホの書きかけ-${op}`)
      await expectConfirmAndStay(s, id, op, UNSAVED)
      await expect(bodyInput(s.page)).toHaveValue(`スマホの書きかけ-${op}`)
      await expectConfirmAndLeave(s, id, op, UNSAVED)
    }
  }, { viewport: { width: 390, height: 844 }, hasTouch: true, isMobile: true })
})

test('11: 画像のアップロードが成功して本文へ挿入された後は、保存するまで未保存の確認が出る', async ({ browser }) => {
  await withPost(browser, TEAM_ADMIN, { teamId: '1', visibility: 'MEMBERS_ONLY' }, async (s, id) => {
    await openEditorByRouter(s.page, id)
    await waitEditor(s.page)
    await disableAutoSave(s.page)
    const issued = s.page.waitForResponse(r => r.url().endsWith('/api/v1/blog/media/upload-url'))
    await titleInput(s.page).click()
    await selectImage(s.page)
    const res = await issued
    expect(res.status()).toBe(200)
    const data = ((await res.json()) as { data: { media_id: number, upload_url: string, file_key: string } }).data
    console.log(`[cleanup-target] post=${id} media=${data.media_id} key=${data.file_key}`)
    // 保存先の有無は、BE が発行した送信先へ実際につながるかで決める（HTTP の応答があれば到達できる）
    const origin = new URL(data.upload_url).origin
    const reachable = await s.page.request.get(origin, { timeout: 5_000 }).then(() => true, () => false)
    test.skip(!reachable, `オブジェクトストレージ（${origin}）につながらないので、アップロードの成功は確かめられない`)

    await expect(bodyInput(s.page)).toHaveValue(`はじめ\n\n![${PNG.name}](${data.file_key})`, { timeout: 60_000 })
    await expect(s.page.locator('progress')).toHaveCount(0)
    for (const op of OPS) await expectConfirmAndStay(s, id, op, UNSAVED)
    await pressSave(s.page, 200)
    await expectLeaveFreely(s, id, 'arrow', '画像を挿入して保存した後')
    await openEditorByRouter(s.page, id)
    await waitEditor(s.page)
    await expect(bodyInput(s.page)).toHaveValue(new RegExp(`!\\[${PNG.name}\\]\\(`))
    console.log(`[upload] 読み直した本文: ${JSON.stringify((await bodyInput(s.page).inputValue()).slice(0, 160))}`)
    await titleInput(s.page).click()
    await expectLeaveFreely(s, id, 'reload', '画像を挿入して保存した後')
  })
})

const logoutButton = (page: Page) => page.getByRole('button', { name: 'ログアウト', exact: true }).filter({ visible: true }).first()
const SESSION_ENDED = 'ログインが切れているため保存できません。入力した内容を書き写してから、ログインし直してください。'

/** ログアウトの入口。ヘッダーはデスクトップ幅、サイドメニューはモバイル幅のドロワーにだけ出る。 */
const LOGOUT_ENTRIES = [
  { id: '12a', name: 'ヘッダー', viewport: { width: 1280, height: 720 }, open: async (_page: Page) => {} },
  {
    id: '12b',
    name: 'サイドメニュー',
    viewport: { width: 390, height: 844 },
    open: async (page: Page) => {
      if (await logoutButton(page).isVisible()) return
      await page.getByRole('button', { name: 'メニューを開く', exact: true }).click()
      await expect(logoutButton(page)).toBeVisible()
    },
  },
]

/** ログアウトやセッション切れでそのセッションは使えなくなるので、使い回さない専用のログインで開く。 */
async function withDedicatedSession(
  browser: Browser,
  options: BrowserContextOptions,
  body: (s: Session, id: number, requests: string[]) => Promise<void>,
) {
  const owner = await openAs(browser, OWNER)
  const id = await createPost(owner.page)
  const cached = states.get(OWNER)
  states.delete(OWNER)
  const s = await openAs(browser, OWNER, options)
  states.set(OWNER, cached)
  try {
    await openEditor(s.page, id)
    await bodyInput(s.page).click()
    await bodyInput(s.page).fill('ログアウト前の書きかけ')
    const requests: string[] = []
    s.page.on('request', (request) => {
      const path = new URL(request.url()).pathname
      if (path.startsWith('/api/')) requests.push(`${request.method()} ${path}`)
    })
    s.dialogs.log = []
    await body(s, id, requests)
  }
  finally {
    await s.context.close()
    await deletePost(owner.page, id)
    await owner.context.close()
  }
}

const saveButton = (page: Page) => page.getByRole('button', { name: '保存', exact: true })

for (const entry of LOGOUT_ENTRIES) {
  test(`${entry.id}: ${entry.name}のログアウトを取り消すとログアウトせず、「保存」が成功する`, async ({ browser }) => {
    await withDedicatedSession(browser, { viewport: entry.viewport }, async (s, id, requests) => {
      await disableAutoSave(s.page)
      await entry.open(s.page)
      s.dialogs.accept = false
      await logoutButton(s.page).click()
      await expect.poll(() => s.dialogs.log.length, { timeout: 15_000 }).toBeGreaterThan(0)
      await s.page.waitForTimeout(1_000)
      expect(s.dialogs.log).toEqual([{ type: 'confirm', message: UNSAVED }])
      expect(requests.filter(r => r.includes('/auth/logout')), 'ログアウトは送らない').toEqual([])
      await expect(s.page).toHaveURL(onEditor(id))
      await expect(bodyInput(s.page)).toHaveValue('ログアウト前の書きかけ')

      // サイドメニューのドロワーを閉じてから保存する
      if (entry.id === '12b') await s.page.keyboard.press('Escape')
      const saved = s.page.waitForResponse(
        r => r.request().method() === 'PUT' && new URL(r.url()).pathname === `/api/v1/users/me/blog/posts/${id}`,
        { timeout: 60_000 },
      )
      await saveButton(s.page).click()
      expect((await saved).status()).toBe(200)
      console.log(`[logout ${entry.name}] 取り消し後の保存: 200 requests=${JSON.stringify(requests)}`)
    })
  })

  test(`${entry.id}: ${entry.name}のログアウトを承諾すると、確認は 1 回だけで /login へ移る`, async ({ browser }) => {
    await withDedicatedSession(browser, { viewport: entry.viewport }, async (s, _id, requests) => {
      await disableAutoSave(s.page)
      await entry.open(s.page)
      s.dialogs.accept = true
      await logoutButton(s.page).click()
      await expect(s.page).toHaveURL(url => url.pathname === '/login', { timeout: 60_000 })
      await s.page.waitForTimeout(1_000)
      expect(s.dialogs.log).toEqual([{ type: 'confirm', message: UNSAVED }])
      expect(requests.filter(r => r.includes('/auth/logout'))).toHaveLength(1)
    })
  })
}

test('12c: セッションが切れて確認を取り消した後は、確認が繰り返されず、「保存」は送らずに案内を出す', async ({ browser }) => {
  await withDedicatedSession(browser, {}, async (s, id, requests) => {
    await expect(s.page.locator('#autosave-toggle')).toBeChecked()
    s.dialogs.accept = false
    await s.context.clearCookies()
    // 自動保存（30 秒ごと）が 401 になり、/login への遷移で確認が出る
    await expect.poll(() => s.dialogs.log.length, { timeout: 90_000 }).toBeGreaterThan(0)
    // 自動保存の周期の 2 回分を超えて待つ
    await s.page.waitForTimeout(65_000)
    expect(s.dialogs.log, '確認は 1 回だけ').toEqual([{ type: 'confirm', message: UNSAVED }])
    await expect(s.page).toHaveURL(onEditor(id))

    requests.length = 0
    await saveButton(s.page).click()
    await expect(s.page.getByText(SESSION_ENDED).first()).toBeVisible()
    await s.page.waitForTimeout(2_000)
    expect(requests.filter(r => r.startsWith('PUT ')), 'PUT は送らない').toEqual([])
    expect(s.dialogs.log).toHaveLength(1)
    await expect(bodyInput(s.page)).toHaveValue('ログアウト前の書きかけ')
    console.log(`[session-ended] dialogs=${JSON.stringify(s.dialogs.log)} requests=${JSON.stringify(requests)}`)
  })
})

test('13: お知らせ登録の応答待ちの間は「送信中」の確認が出て、公開後の自動遷移では出ない', async ({ browser }) => {
  await withPost(browser, TEAM_ADMIN, { teamId: '1', visibility: 'MEMBERS_ONLY' }, async (s, id) => {
    let announcementId: number | undefined
    try {
      await openEditorByRouter(s.page, id)
      await waitEditor(s.page)
      await disableAutoSave(s.page)
      await s.page.locator('#displayInAnnouncement').check()
      const hold = await holdRequest(s.page, 'POST', p => p === '/api/v1/teams/1/announcements')
      const registered = s.page.waitForResponse(
        r => new URL(r.url()).pathname === '/api/v1/teams/1/announcements' && r.request().method() === 'POST',
        { timeout: 180_000 },
      )
      await s.page.getByTestId('blog-publish-now-button').click()
      await expect.poll(() => hold.held.length, { timeout: 30_000 }).toBe(1)
      for (const op of OPS) await expectConfirmAndStay(s, id, op, PENDING)
      s.dialogs.log = []
      hold.release()
      const res = await registered
      expect([200, 201]).toContain(res.status())
      announcementId = ((await res.json()) as { data: { id: number } }).data.id
      console.log(`[cleanup-target] post=${id} announcement=${announcementId}`)
      await expect(s.page).not.toHaveURL(onEditor(id), { timeout: 60_000 })
      await s.page.waitForTimeout(1_000)
      expect(s.dialogs.log, '公開後の自動遷移の確認').toEqual([])
    }
    finally {
      if (announcementId !== undefined) {
        const res = await s.page.request.delete(`${API}/api/v1/teams/1/announcements/${announcementId}`)
        expect([200, 204], `お知らせ ${announcementId} の削除: ${res.status()}`).toContain(res.status())
      }
    }
  })
})

test('14: 公開範囲を変えて元に戻すと、離脱で出ない', async ({ browser }) => {
  await withPost(browser, OWNER, {}, async (s, id) => {
    for (const op of OPS) {
      await openEditor(s.page, id)
      await disableAutoSave(s.page)
      const select = s.page.getByTestId('blog-visibility-select')
      const options = s.page.getByRole('option')
      await select.click()
      const original = (await s.page.getByRole('option', { selected: true }).innerText()).trim()
      await s.page.getByRole('option', { selected: false }).first().click()
      await expect(options).toHaveCount(0)
      await expect(select).not.toContainText(original)
      await select.click()
      await s.page.getByRole('option', { name: original, exact: true }).click()
      await expect(options).toHaveCount(0)
      await expect(select).toContainText(original)
      await expectLeaveFreely(s, id, op, '公開範囲を元に戻した後')
    }
  })
})
