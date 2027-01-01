import { test, expect, type BrowserContext, type Page } from '@playwright/test'
import { readFile, writeFile } from 'node:fs/promises'
import path from 'node:path'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

// 既存の検体入りBEを1起動につき1回使用。繰返しは外側の正規実機手順でBEを再起動する。
// 変更対象の再開は必ず画面から行い、APIで代行しない。
type Actor = { code: string; userId: number; email: string; password: string }
type State = {
  delayed: { pending: number }
  organization: { pending: number }
  quarantine: {
    publications: string[]; completed: number; pending: number
    deliveries: Partial<Record<'QUARANTINED', Record<string, number>>>
  }
  auditCount: number
}
const run = process.env.L1M_E2E_RUN_DIR ?? path.resolve(process.cwd(), '../backend/build/l1m-real-e2e')
const baseURL = process.env.BASE_URL ?? 'http://localhost:3001'
const apiBaseURL = process.env.API_BASE_URL ?? 'http://localhost:8081'
const target = '/system-admin/module-events'

test('既存メニューから隔離一覧・理由付き再開と権限境界を実BEで確認する', async ({ browser }) => {
  // 検体の実listener完了待ちと5視点の実認証を含む。HTTP mockや固定sleepは使わない。
  test.setTimeout(240_000)
  const actors = JSON.parse(await readFile(path.join(run, 'actors.json'), 'utf8')) as Actor[]
  expect(actors).toHaveLength(11)
  const quarantineAdmins = ['ja', 'en', 'zh', 'ko', 'es', 'de'].map(locale => {
    const actor = actors.find(value => value.code === `admin-${locale}`)
    if (!actor) throw new Error('隔離通知の確認用actorが見つかりません')
    return actor
  })
  const contexts: BrowserContext[] = []
  const state = async (): Promise<State> => JSON.parse(await readFile(path.join(run, 'state.json'), 'utf8')) as State
  const command = (name: string) => writeFile(path.join(run, 'controls', name), '', { flag: 'wx' })
  async function pageFor(code?: string): Promise<Page> {
    const context = await browser.newContext({ baseURL, storageState: { cookies: [], origins: [] }, locale: 'ja-JP', timezoneId: 'Asia/Tokyo' })
    contexts.push(context)
    await context.addCookies([{ name: 'i18n_locale', value: 'ja', url: baseURL }])
    const page = await context.newPage()
    if (code) {
      const actor = actors.find(value => value.code === code)
      if (!actor) throw new Error('検体actorが見つかりません')
      await loginViaApi(page, actor, { apiBaseUrl: apiBaseURL })
    }
    return page
  }
  try {
    const system = await pageFor('system')
    await command('release-delayed')
    await expect.poll(async () => {
      const value = await state()
      return value.delayed.pending === 0 && value.organization.pending === 0
    }, { timeout: 100_000 }).toBe(true)
    await command('revoke-and-seed-quarantine')
    // ID作成直後はIN_PROGRESS。既存L1-M検体と同じく隔離通知の配送まで待つ。
    await expect.poll(async () => {
      const { quarantine } = await state()
      return quarantine.publications.length === 2 && quarantineAdmins.every(actor =>
        (quarantine.deliveries.QUARANTINED?.[String(actor.userId)] ?? 0) === 1)
    }, { timeout: 100_000 }).toBe(true)
    const ids = (await state()).quarantine.publications

    await test.step('SYSTEM_ADMINは管理メニューから到達し390pxでも一覧を読める', async () => {
      await system.goto('/dashboard')
      await waitForHydration(system)
      await system.getByTestId('global-sidebar').locator('a[href="/system-admin"]').click()
      const link = system.locator(`a[href="${target}"]`)
      await expect(link).toHaveCount(1)
      await link.click()
      await expect(system).toHaveURL(new RegExp(`${target}$`))
      await expect(system.getByTestId('module-event-row')).toHaveCount(2)
      for (const id of ids) await expect(system.getByTestId('module-event-row').filter({ hasText: id })).toHaveCount(1)
      await system.setViewportSize({ width: 390, height: 844 })
      expect(await system.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
      await system.screenshot({ path: test.info().outputPath('quarantine-list-mobile.png'), fullPage: true })
    })

    await test.step('MEMBER・チーム/組織管理者・他テナントは導線なし、直打ちも拒否', async () => {
      for (const code of ['member', 'admin-ja', 'org-admin', 'outsider']) {
        const page = await pageFor(code)
        await page.goto('/dashboard')
        await waitForHydration(page)
        await expect(page.getByTestId('global-sidebar').locator('a[href="/system-admin"]')).toHaveCount(0)
        await expect(page.locator(`a[href="${target}"]`)).toHaveCount(0)
        const listRequests: string[] = []
        page.on('request', request => {
          if (new URL(request.url()).pathname === '/api/v1/system-admin/module-events') listRequests.push(request.url())
        })
        await page.goto(target)
        await expect(page).toHaveURL(/\/dashboard$/)
        await expect(page.getByTestId('module-event-row')).toHaveCount(0)
        expect(listRequests).toHaveLength(0)
      }
      const anonymous = await pageFor()
      await anonymous.goto(target)
      await expect(anonymous).toHaveURL(/\/login(?:\?|$)/)
      expect(new URL(anonymous.url()).searchParams.get('redirect')).toBe(target)
    })

    await test.step('取消・理由境界はPOSTなし、UIから1件ずつ204受付と監査を確認する', async () => {
      const resumeRequests: string[] = []
      system.on('request', request => {
        if (request.method() === 'POST' && new URL(request.url()).pathname.startsWith('/api/v1/system-admin/module-events/')) resumeRequests.push(request.url())
      })
      const first = system.getByTestId('module-event-row').filter({ hasText: ids[0] })
      await first.getByTestId('module-event-open-resume').click()
      await expect(system.getByTestId('resume-publication-id')).toHaveText(ids[0]!)
      await system.getByTestId('module-event-cancel').click()
      expect(resumeRequests).toHaveLength(0)
      await first.getByTestId('module-event-open-resume').click()
      const reason = system.getByLabel('再開理由', { exact: true })
      for (const value of ['', '   ', 'x'.repeat(501)]) {
        await reason.fill(value)
        await system.getByTestId('module-event-submit').click()
        await expect(system.locator('#module-event-reason-error')).not.toBeEmpty()
        expect(resumeRequests).toHaveLength(0)
      }
      await reason.fill('  x  ')
      const resumed = system.waitForResponse(response => response.request().method() === 'POST' && new URL(response.url()).pathname.endsWith(`/${ids[0]}/resume`))
      await system.getByTestId('module-event-submit').click()
      expect((await resumed).status()).toBe(204)
      await expect(system.getByTestId('module-event-accepted')).toContainText('業務処理の復旧完了を意味しません')
      await expect(first).toHaveCount(0)
      await expect.poll(async () => (await state()).auditCount).toBe(1)
      expect(resumeRequests).toHaveLength(1)
      await system.getByTestId('module-event-row').filter({ hasText: ids[1] }).getByTestId('module-event-open-resume').click()
      await reason.fill('x'.repeat(500))
      const second = system.waitForResponse(response => response.request().method() === 'POST' && new URL(response.url()).pathname.endsWith(`/${ids[1]}/resume`))
      await system.getByTestId('module-event-submit').click()
      expect((await second).status()).toBe(204)
      await expect(system.getByTestId('module-event-empty')).toBeVisible()
      await expect.poll(async () => (await state()).auditCount).toBe(2)
      expect(resumeRequests).toHaveLength(2)
      await system.screenshot({ path: test.info().outputPath('resume-accepted-mobile.png'), fullPage: true })
      await command('release-last')
      await expect.poll(async () => (await state()).quarantine.completed, { timeout: 100_000 }).toBe(2)
    })
  } finally {
    for (const context of contexts) await context.close()
    // 検体データ・プロセスの終了は既存実機runnerの所有者がcontrols/shutdownで行う。
  }
})
