import { readFile } from 'node:fs/promises'
import { expect, test, type Browser, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration, waitForSpinnerGone } from '../helpers/wait'
import { dismissPermissionSetupDialogIfShown } from '../helpers/circulation-real'

interface FixtureActor { accountId: number; email: string }
interface HistoricalFixture {
  state: 'PREPARED'
  team: { slug: string; numericId: number }
  actors: Record<'admin' | 'selfMember' | 'delegatedDeputy' | 'plainDeputy' | 'outsider', FixtureActor>
  pages: { main: { id: number }; yearly: { id: number } }
  profiles: { main: { id: number }; yearly: { id: number; bioTag: string }; deleteTarget: { id: number } }
}

const apiBase = process.env.API_BASE_URL ?? 'http://localhost:18089'
const fixturePath = process.env.CMP_0508_FIXTURE_FILE
const fixturePhoto = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAABAAAAAQCAIAAACQkWg2AAAAFklEQVR4nGOQqYojCTGMahjVMHw1AAB26/QBRINvEAAAAABJRU5ErkJggg==', 'base64')
test.describe.configure({ mode: 'serial' })
test.skip(!fixturePath, '専用テナントと使い捨てアカウントの fixture が必要')
test.use({ storageState: { cookies: [], origins: [] }, trace: 'off', video: 'off' })

let fixture: HistoricalFixture
test.beforeAll(async () => {
  const data = JSON.parse(await readFile(fixturePath!, 'utf-8')) as HistoricalFixture
  expect(data.state).toBe('PREPARED')
  expect(data.team.slug).toMatch(/^cmp2609180508-/)
  expect(new Set(Object.values(data.actors).map(actor => actor.accountId)).size).toBe(5)
  fixture = data
})

async function useActor(
  browser: Browser,
  actor: FixtureActor,
  run: (page: Page) => Promise<void>,
  viewport?: { width: number; height: number },
) {
  const password = process.env.TEST_USER_PASSWORD
  if (!password) throw new Error('TEST_USER_PASSWORD が未設定')
  const context = await browser.newContext({
    baseURL: test.info().project.use.baseURL,
    viewport,
    locale: 'ja-JP',
    storageState: { cookies: [], origins: [] },
  })
  try {
    const page = await context.newPage()
    await loginViaApi(page, { email: actor.email, password }, { apiBaseUrl: apiBase })
    const me = await page.request.get(`${apiBase}/api/v1/users/me`)
    expect(me.status()).toBe(200)
    expect((await me.json()).data.id).toBe(actor.accountId)
    await run(page)
  } finally {
    await context.close()
  }
}

async function openIntroductions(page: Page) {
  await page.goto(`/teams/${fixture.team.slug}`, { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  await waitForSpinnerGone(page)
  await dismissPermissionSetupDialogIfShown(page)
  await page.getByRole('tablist').getByRole('link', { name: /メンバー$/ }).first().click()
  const introductions = page.getByTestId('scope-member-subnav-member-profiles')
  await introductions.click()
  await expect(page).toHaveURL(/\/member-profiles(?:[/?#]|$)/)
}

async function openIntroductionPage(page: Page, pageId: number) {
  await page.getByTestId(`member-profile-page-${pageId}`).getByRole('button', { name: /メンバーを見る|View members|開く|Open/i }).click()
}

async function expectLoadedPhoto(page: Page, profileId: number) {
  const photo = page.getByTestId(`member-profile-photo-${profileId}`).first()
  await expect(photo).toBeVisible()
  await expect.poll(() => photo.evaluate((img: HTMLImageElement) => img.complete && img.naturalWidth > 0)).toBe(true)
}

test('管理者の許可がある本人だけが自己紹介を編集できる', async ({ browser }) => {
  test.setTimeout(180_000)
  const edit = `member-profile-self-edit-${fixture.profiles.main.id}`
  const bio = `本人による実機更新 ${fixture.team.slug}`
  await useActor(browser, fixture.actors.admin, async (page) => {
    await openIntroductions(page)
    const toggle = page.getByTestId(`member-page-self-edit-${fixture.pages.main.id}`)
    await expect(toggle).toHaveAttribute('aria-pressed', 'false')
    await toggle.click()
    await expect(toggle).toHaveAttribute('aria-pressed', 'true')
  })
  await useActor(browser, fixture.actors.selfMember, async (page) => {
    await openIntroductions(page)
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth)).toBe(390)
    for (const fixturePage of [fixture.pages.main, fixture.pages.yearly]) {
      const status = page.getByTestId(`member-profile-page-${fixturePage.id}`).getByText('公開中', { exact: true })
      await expect(status).toBeVisible()
      expect(await status.evaluate(node => getComputedStyle(node).whiteSpace)).toBe('nowrap')
    }
    await openIntroductionPage(page, fixture.pages.main.id)
    const profileCard = page.getByTestId(`member-profile-card-open-${fixture.profiles.main.id}`)
    const editButton = page.getByTestId(edit)
    await expect(editButton).toBeVisible()
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth)).toBe(390)
    const profileBounds = await profileCard.boundingBox()
    const editBounds = await editButton.boundingBox()
    if (!profileBounds || !editBounds) throw new Error('本人カードと編集ボタンの表示位置を取得できません')
    expect(editBounds.y).toBeGreaterThanOrEqual(profileBounds.y + profileBounds.height)
    await editButton.click()
    await page.getByTestId('member-self-edit-bio').fill(bio)
    await page.getByTestId('member-self-edit-save').click()
    await expect(page.getByTestId(`member-profile-card-open-${fixture.profiles.main.id}`)).toContainText(bio)
    await expect(page.getByTestId(`member-card-delete-${fixture.profiles.main.id}`)).toHaveCount(0)
    await page.getByTestId(edit).click()
    await page.getByTestId('member-self-edit-photo').setInputFiles({ name: 'historical-fixture.png', mimeType: 'image/png', buffer: fixturePhoto })
    const [upload] = await Promise.all([
      page.waitForResponse(response => response.request().method() === 'POST'
        && new URL(response.url()).pathname.endsWith(`/team/members/${fixture.profiles.main.id}/photo`)),
      page.getByTestId('member-self-edit-photo-upload').click(),
    ])
    expect(upload.ok()).toBe(true)
    await page.keyboard.press('Escape')
    await expectLoadedPhoto(page, fixture.profiles.main.id)
    await openIntroductions(page)
    await openIntroductionPage(page, fixture.pages.yearly.id)
    await expect(page.getByTestId(`member-profile-card-open-${fixture.profiles.yearly.id}`)).toContainText(fixture.profiles.yearly.bioTag)
    await expect(page.getByTestId(`member-profile-self-edit-${fixture.profiles.yearly.id}`)).toHaveCount(0)
  }, { width: 390, height: 844 })
})

test('個別削除は紹介管理を委任された副管理者だけに表示され、対象外カードが残る', async ({ browser }) => {
  test.setTimeout(180_000)
  const target = `member-profile-card-open-${fixture.profiles.deleteTarget.id}`
  const remove = `member-card-delete-${fixture.profiles.deleteTarget.id}`
  await useActor(browser, fixture.actors.plainDeputy, async (page) => {
    await openIntroductions(page)
    await openIntroductionPage(page, fixture.pages.yearly.id)
    await expect(page.getByTestId(target)).toBeVisible()
    await expect(page.getByTestId(remove)).toHaveCount(0)
  })
  await useActor(browser, fixture.actors.delegatedDeputy, async (page) => {
    await openIntroductions(page)
    await openIntroductionPage(page, fixture.pages.yearly.id)
    await page.getByTestId(remove).click()
    await expect(page.getByTestId('member-delete-confirm-dialog')).toBeVisible()
    await page.getByTestId('member-delete-confirm-cancel').click()
    await expect(page.getByTestId(target)).toBeVisible()
    await page.getByTestId(remove).click()
    await page.getByTestId('member-delete-confirm-submit').click()
    await expect(page.getByTestId(target)).toHaveCount(0)
    await expect(page.getByTestId(`member-profile-card-open-${fixture.profiles.yearly.id}`)).toBeVisible()
  })
})

test('非所属者は紹介の直URLを開けず、退会確認も紹介の掲載選択を追加しない', async ({ browser }) => {
  test.setTimeout(180_000)
  await useActor(browser, fixture.actors.outsider, async (page) => {
    await page.goto(`/teams/${fixture.team.slug}/member-profiles`, { waitUntil: 'domcontentloaded' })
    await waitForHydration(page)
    await expect(page.getByText(/見つかりません|not found/i).first()).toBeVisible()
    await expect(page.getByTestId(`member-profile-page-${fixture.pages.main.id}`)).toHaveCount(0)
    const photo = await page.request.get(`${apiBase}/api/v1/team/members/${fixture.profiles.main.id}/photo`)
    expect([403, 404]).toContain(photo.status())
  })
  await useActor(browser, fixture.actors.selfMember, async (page) => {
    await page.goto('/settings/account', { waitUntil: 'domcontentloaded' })
    await waitForHydration(page)
    await page.getByRole('button', { name: /アカウントを削除|Delete account/i }).first().click()
    const confirm = page.getByRole('alertdialog')
    const retentionChoice = /紹介.{0,10}(?:残す|残さない|掲載)|(?:keep|remove) your member profiles/i
    await expect(confirm).toBeVisible()
    await expect(confirm).not.toContainText(retentionChoice)
    await expect(confirm.getByRole('radio')).toHaveCount(0)
    await confirm.getByRole('button', { name: /削除の手続きへ進む|Continue/i }).click()
    const preview = page.getByTestId('settings-deletion-preview-dialog')
    await expect(preview).toBeVisible()
    await expect(preview).not.toContainText(retentionChoice)
    await expect(preview.getByRole('radio')).toHaveCount(0)
    await expect(page.getByTestId('settings-deletion-preview-delete-button')).toBeDisabled()
    await preview.getByRole('button', { name: /キャンセル|Cancel/i }).click()
    await expect(preview).toBeHidden()
  })
})

test('チーム退出後も公開中の年度紹介は残り、元会員はチームへ入れない', async ({ browser }) => {
  test.setTimeout(180_000)
  const annual = `member-profile-card-open-${fixture.profiles.yearly.id}`
  await useActor(browser, fixture.actors.selfMember, async (page) => {
    await openIntroductions(page)
    await openIntroductionPage(page, fixture.pages.yearly.id)
    await expect(page.getByTestId(annual)).toContainText(fixture.profiles.yearly.bioTag)
    await page.goto(`/teams/${fixture.team.slug}`, { waitUntil: 'domcontentloaded' })
    await waitForHydration(page)
    await dismissPermissionSetupDialogIfShown(page)
    await page.getByTestId('team-leave-button').click()
    const dialog = page.getByRole('dialog')
    await expect(dialog).toBeVisible()
    await expect(dialog.getByRole('radio')).toHaveCount(0)
    await dialog.getByRole('button', { name: /退出する|^Leave$/i }).click()
    await expect(page).toHaveURL(/\/dashboard(?:[/?#]|$)/)
    await page.goto(`/teams/${fixture.team.slug}/member-profiles`, { waitUntil: 'domcontentloaded' })
    await expect(page.getByText(/見つかりません|not found/i).first()).toBeVisible()
    await expect(page.getByTestId(annual)).toHaveCount(0)
  })
  await useActor(browser, fixture.actors.admin, async (page) => {
    await openIntroductions(page)
    await openIntroductionPage(page, fixture.pages.yearly.id)
    await expect(page.getByTestId(annual)).toContainText(fixture.profiles.yearly.bioTag)
    await openIntroductions(page)
    await openIntroductionPage(page, fixture.pages.main.id)
    await expectLoadedPhoto(page, fixture.profiles.main.id)
  })
})
