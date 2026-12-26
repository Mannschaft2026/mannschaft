import type { Page } from '@playwright/test'

/**
 * 未ログインでも読める公開フラグ API（GET /api/v1/public/feature-flags）を「閉鎖が開」で返すモック
 * （先行リリース A4-1。CMP-261201-2347）。
 *
 * 範囲外ルート（`app/constants/extendedScopeRoutes.generated.ts`）を開くと、feature-gate ミドルウェアが
 * 閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED` をこの API から取る。モック E2E は BE を立てないので、
 * 返さないと取得失敗（503）になり、catch-all が空配列を返すと閉鎖（404）になる。範囲外画面そのものを検証する
 * モック E2E は、これで閉鎖を開にしてから従来どおり画面を検証する。
 *
 * Playwright は後から登録した route を優先するので、spec 独自の catch-all（`**\/api/v1/**`）より後に呼ぶこと。
 * SSR からの取得はブラウザを通らずモックできないが、SSR で取得に失敗した判定はクライアントへ持ち越され、
 * クライアントの取得がこのモックに当たる。
 */
export async function mockExtendedScopeOpen(page: Page): Promise<void> {
  await page.route('**/api/v1/public/feature-flags', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      headers: { 'Cache-Control': 'no-cache' },
      body: JSON.stringify({ data: [{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: true }] }),
    })
  })
}

/** global feature-gate を通過させるための公開フィーチャーフラグモック（閉鎖キーも開で返す）。 */
export async function mockFeatureFlags(page: Page, keys: string[] = ['FEATURE_SHIFT_ENABLED']): Promise<void> {
  await page.route('**/api/v1/feature-flags', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ data: keys.map(flagKey => ({ flagKey, enabled: true })) }),
    })
  })
  await mockExtendedScopeOpen(page)
}
