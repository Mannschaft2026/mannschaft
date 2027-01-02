/**
 * CMP-261125-2116 / #6686。モバイルのホームとチーム画面からシフト一覧を開く。
 * 実行は frontend で npx playwright test -c playwright-cmp261125-2116.config.ts。専用設定でのみ収集する。
 * シフトが有効で表示設定がオンのチームを両ユーザーのタグ先頭ページに用意する。
 * SHIFT_2116_TEAM_SLUG と両者に見える一意の公開済みシフト表名 SHIFT_2116_TITLE、
 * SHIFT_2116_{MEMBER,DEPUTY_ADMIN}_{EMAIL,PASSWORD} を検証環境で指定する。
 * データと権限の変更は行わない。ボードの操作権限は 1336・2114 の試験範囲。
 */
import { expect, test } from '@playwright/test'
import { loginViaApi } from './e2e/fixtures/auth'
import { waitForHydration } from './e2e/helpers/wait'

function required(key: string): string {
  const value = process.env[`SHIFT_2116_${key}`]
  if (!value) throw new Error(`実機テストに SHIFT_2116_${key} が必要です`)
  return value
}

test.use({
  viewport: { width: 390, height: 844 },
  hasTouch: true,
  isMobile: true,
  storageState: { cookies: [], origins: [] },
})

for (const role of ['MEMBER', 'DEPUTY_ADMIN']) {
  for (const home of [true, false]) {
    test(`390px ${role} が${home ? 'ホームのチームパネル' : 'チーム画面'}から一覧を開ける`, async ({ page }) => {
      const slug = required('TEAM_SLUG')
      const title = required('TITLE')
      const teamPath = `/teams/${encodeURIComponent(slug)}`
      const shifts = `${teamPath}/shifts`
      await loginViaApi(page, {
        email: required(`${role}_EMAIL`),
        password: required(`${role}_PASSWORD`),
      })
      // 誤った権限のアカウントで試験が通ることを防ぐ。
      const dashboard = await page.request.get(
        `${process.env.API_BASE_URL ?? ''}/api/v1/dashboard/team/${encodeURIComponent(slug)}`,
      )
      expect(dashboard.status()).toBe(200)
      expect((await dashboard.json()).data.viewer_role).toBe(role)

      await page.goto(home ? '/dashboard' : teamPath, { waitUntil: 'domcontentloaded' })
      await waitForHydration(page)
      const main = page.getByRole('main')
      if (home) {
        const tab = main.getByTestId('scope-segment-TEAM')
        await tab.tap()
        await expect(tab).toHaveAttribute('aria-selected', 'true')
        const chip = main.getByTestId(`scope-tab-chip-TEAM-${slug}`)
        await expect(chip).toBeVisible()
        // 選択済みのタグを再タップするとチーム画面に移動してしまう。
        if (await chip.getAttribute('aria-pressed') !== 'true') await chip.tap()
        await expect(chip).toHaveAttribute('aria-pressed', 'true')
        await expect(page).toHaveURL('/dashboard')
      }

      const source = home ? main.locator('#scope-panel-TEAM') : main
      const shortcut = source.locator(`a[href="${shifts}"]:visible`)
      await expect(shortcut).toHaveAccessibleName(/\S/)
      await shortcut.tap()
      await expect(page).toHaveURL(shifts)
      await expect(main.getByRole('tabpanel').getByText(title, { exact: true })).toBeVisible()
    })
  }
}
