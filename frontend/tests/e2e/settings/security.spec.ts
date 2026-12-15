import { test, expect } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'

// 本物の UA 文字列を使う（parseUserAgent が正しくブラウザ・OS を検出できるように）
// parseUserAgent('Chrome on Windows') は browser='Chrome', os='' (Windows NT を含まない) になり
// deviceLabel が 'Chrome' のみ表示される。本物の UA を使うことで 'Windows の Chrome' と表示される。
const REAL_UA =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36'

const MOCK_SESSIONS = {
  data: [
    {
      id: 1,
      ipAddress: '192.168.1.1',
      userAgent: REAL_UA,
      current: true,
      createdAt: '2026-03-01T10:00:00Z',
      lastActiveAt: '2026-04-04T10:00:00Z',
    },
  ],
}

const MOCK_WEBAUTHN = { data: [] }

// /api/v1/settings/nav のレスポンス: features を返さないと useNavSettingsStore.loadFromServer が
// undefined.filter() でクラッシュする
const MOCK_NAV_SETTINGS = {
  data: {
    features: [],
  },
}

// /api/v1/users/me の最低限レスポンス: useAuthStore や other composables が参照するフィールドを含む
const MOCK_ME = {
  data: {
    id: 1,
    email: 'test@example.com',
    firstName: 'テスト',
    lastName: 'ユーザー',
    avatarUrl: null,
    systemRole: null,
    timezone: 'Asia/Tokyo',
    twoFaEnabled: false,
    hasPassword: true,
  },
}

// インボックスサマリ: byState が空オブジェクトで OK（summaryByState は Record<string, number>）
const MOCK_INBOX_SUMMARY = {
  data: {
    byState: {},
    byPriority: {},
    bySourceType: {},
  },
}

// ページネーション形式の空レスポンス（通知系 API が content/items を参照するため）
const MOCK_PAGINATED_EMPTY = {
  data: {
    content: [],
    totalElements: 0,
    totalPages: 0,
    size: 20,
    number: 0,
  },
}

async function mockSecurityApis(page: import('@playwright/test').Page) {
  // auth ミドルウェアが useAuthStore.isAuthenticated をチェックするため、
  // localStorage に currentUser を設定して認証済み状態を作る
  await page.addInitScript(() => {
    localStorage.setItem(
      'currentUser',
      JSON.stringify({
        id: 1,
        email: 'test@example.com',
        fullName: 'テスト ユーザー',
        profileImageUrl: null,
        systemRole: null,
        timezone: 'Asia/Tokyo',
      }),
    )
  })

  // キャッチオール: 未モックのAPIエンドポイントが500/401を返してページ状態に影響しないよう空データを返す
  await page.route('**/api/v1/**', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ data: [] }),
    })
  })
  // 特定のモックは後から登録して上書きする（Playwrightは後着優先）
  // ナビゲーション設定: { data: { features: [] } } の shape が必要
  await page.route('**/api/v1/settings/nav**', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify(MOCK_NAV_SETTINGS),
    })
  })
  // ユーザー情報: 最低限のフィールドを返す
  await page.route('**/api/v1/users/me**', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify(MOCK_ME),
    })
  })
  // インボックスサマリ: { byState: {}, ... } の shape が必要
  await page.route('**/api/v1/inbox/summary**', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify(MOCK_INBOX_SUMMARY),
    })
  })
  // 通知系API（content 配列を参照するもの）
  await page.route('**/api/v1/notifications**', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify(MOCK_PAGINATED_EMPTY),
    })
  })
  // セッション一覧
  await page.route('**/api/v1/auth/sessions**', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify(MOCK_SESSIONS),
    })
  })
  // WebAuthn資格情報
  await page.route('**/api/v1/auth/webauthn/credentials**', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify(MOCK_WEBAUTHN),
    })
  })
}

/**
 * パスキー登録・削除前の再認証（CMP-261021-1338）の BE 応答をモックする。
 * 手段は GET /reauthenticate-method で決まる。factorStatus/factorCode で再認証の失敗（AUTH_080 等）を再現できる。
 */
async function mockPasskeyManageReauth(
  page: import('@playwright/test').Page,
  method: 'PASSKEY' | 'PASSWORD' | 'PASSWORD_AND_EMAIL_OTP' | 'PASSWORD_AND_SECOND_FACTOR' | 'SECOND_FACTOR' | 'EMAIL_OTP',
  opts: { factorStatus?: number; factorCode?: string } = {},
) {
  await page.route(/\/api\/v1\/auth\/webauthn\/reauthenticate-method(?:\?.*)?$/, async (route) => {
    await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ data: { method } }) })
  })
  await page.route(/\/api\/v1\/auth\/webauthn\/reauthenticate-email-otp(?:\?.*)?$/, async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ data: { maskedEmail: 't***@example.com', expiresInSeconds: 600, resendAfterSeconds: 60 } }),
    })
  })
  await page.route(/\/api\/v1\/auth\/webauthn\/reauthenticate-factor(?:\?.*)?$/, async (route) => {
    if (opts.factorStatus && opts.factorStatus >= 400) {
      await route.fulfill({
        status: opts.factorStatus,
        contentType: 'application/json',
        body: JSON.stringify({ error: { code: opts.factorCode ?? 'AUTH_080', message: 'reauth failed' } }),
      })
      return
    }
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ data: { verifiedUntil: '2026-11-25T03:05:00Z' } }),
    })
  })
}

test.describe('WEBAUTHN-UI-001〜005: パスキー登録・削除UI（登録・削除前の本人確認を含む）', () => {
  test('WEBAUTHN-UI-001: パスキー登録ボタンが表示される', async ({ page }) => {
    // WebAuthn 対応ブラウザをシミュレート
    await page.addInitScript(() => {
      // eslint-disable-next-line @typescript-eslint/no-explicit-any, @typescript-eslint/no-extraneous-class
      ;(window as any).PublicKeyCredential = class {}
    })
    await mockSecurityApis(page)
    await page.goto('/settings/security')
    await waitForHydration(page)
    await expect(page.getByRole('button', { name: /パスキーを登録/i })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('WEBAUTHN-UI-002: 登録ボタンクリックでダイアログが開く', async ({ page }) => {
    await page.addInitScript(() => {
      // eslint-disable-next-line @typescript-eslint/no-explicit-any, @typescript-eslint/no-extraneous-class
      ;(window as any).PublicKeyCredential = class {}
    })
    await mockSecurityApis(page)
    await mockPasskeyManageReauth(page, 'PASSWORD_AND_EMAIL_OTP')
    await page.goto('/settings/security')
    await waitForHydration(page)
    await page.getByRole('button', { name: /パスキーを登録/i }).click()
    await expect(page.getByTestId('passkey-reauth-dialog')).toBeVisible()
    await expect(page.getByTestId('passkey-reauth-send-email')).toBeVisible()
    await expect(page.getByTestId('passkey-reauth-submit')).toBeDisabled()
  })

  test('WEBAUTHN-UI-003: 登録成功後にトーストが表示される', async ({ page }) => {
    // navigator.credentials.create をモック（ページ読み込み前に設定する必要がある）
    await page.addInitScript(() => {
      // PublicKeyCredential クラスを差し替える
      // eslint-disable-next-line @typescript-eslint/no-explicit-any
      const MockPKC = class MockPublicKeyCredential {
        id = 'mock-credential-id'
        rawId = new Uint8Array([1, 2, 3]).buffer
        type = 'public-key'
        response = {
          attestationObject: new Uint8Array([4, 5, 6]).buffer,
          clientDataJSON: new Uint8Array([7, 8, 9]).buffer,
          getPublicKey: () => new Uint8Array([10, 11, 12]).buffer,
        }
      }
      // eslint-disable-next-line @typescript-eslint/no-explicit-any
      ;(window as any).PublicKeyCredential = MockPKC
      navigator.credentials.create = async () => new MockPKC() as unknown as Credential
    })

    // キャッチオールを先に登録し、その後で個別ルートを後着優先で上書きする
    await mockSecurityApis(page)

    // register/begin と register/complete のモック（mockSecurityApis より後に登録 = 後着優先で勝つ）
    await page.route('**/api/v1/auth/webauthn/register/begin', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          data: {
            // btoa('mock-challenge') = base64 文字列（b64urlToBuf が処理できる）
            challenge: btoa('mock-challenge'),
            rpId: 'localhost',
            rpName: 'Mannschaft',
            userId: 1,
            userDisplayName: 'Test User',
          },
        }),
      })
    })
    await page.route('**/api/v1/auth/webauthn/register/complete', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: { message: 'OK' } }),
      })
    })
    // 登録前の再認証（CMP-261021-1338）: 手段はパスワード
    await mockPasskeyManageReauth(page, 'PASSWORD_AND_EMAIL_OTP')

    await page.goto('/settings/security')
    await waitForHydration(page)

    await page.getByRole('button', { name: /パスキーを登録/i }).click()

    // 本人確認が先。この間デバイス名ダイアログは開かない（モーダル on モーダルにしない）
    const reauthDialog = page.getByRole('dialog', { name: '本人確認', exact: true })
    await expect(reauthDialog).toBeVisible({ timeout: 5_000 })
    await expect(page.getByRole('dialog', { name: /パスキーを登録/ })).toHaveCount(0)
    await reauthDialog.locator('#passkeyReauthPassword').fill('TestPass2026!')
    await expect(page.getByTestId('passkey-reauth-submit')).toBeDisabled()
    await page.getByTestId('passkey-reauth-send-email').click()
    await expect(page.getByTestId('passkey-reauth-email-sent')).toBeVisible()
    await page.getByTestId('passkey-reauth-otp').locator('input').first().pressSequentially('123456')
    await reauthDialog.getByRole('button', { name: '本人確認する' }).click()

    // 本人確認が済んでからデバイス名ダイアログが開く
    await expect(reauthDialog).toBeHidden({ timeout: 5_000 })
    await page.getByRole('button', { name: /登録する/i }).click()

    // トースト確認
    await expect(page.getByText(/パスキーを登録しました/i)).toBeVisible({ timeout: 10_000 })
  })

  test('WEBAUTHN-UI-004: 登録の本人確認に失敗するとダイアログ内にエラーが出て、登録は実行されない', async ({ page }) => {
    await page.addInitScript(() => {
      // eslint-disable-next-line @typescript-eslint/no-explicit-any, @typescript-eslint/no-extraneous-class
      ;(window as any).PublicKeyCredential = class {}
    })
    await mockSecurityApis(page)
    let registerBegun = false
    await page.route('**/api/v1/auth/webauthn/register/begin', async (route) => {
      registerBegun = true
      await route.fulfill({ status: 403, contentType: 'application/json', body: '{}' })
    })
    await mockPasskeyManageReauth(page, 'PASSWORD_AND_EMAIL_OTP', { factorStatus: 400, factorCode: 'AUTH_080' })

    await page.goto('/settings/security')
    await waitForHydration(page)
    await page.getByRole('button', { name: /パスキーを登録/i }).click()

    const reauthDialog = page.getByRole('dialog', { name: '本人確認', exact: true })
    await reauthDialog.locator('#passkeyReauthPassword').fill('wrong-password')
    await page.getByTestId('passkey-reauth-otp').locator('input').first().pressSequentially('123456')
    await reauthDialog.getByRole('button', { name: '本人確認する' }).click()

    await expect(reauthDialog.getByText('本人確認に失敗しました。入力内容を確認してください。')).toBeVisible({ timeout: 5_000 })
    await expect(page.getByRole('button', { name: /登録する/i }), '本人確認が済むまでデバイス名ダイアログは開かない').toHaveCount(0)
    expect(registerBegun, '本人確認が済むまで register/begin を呼ばないこと').toBe(false)
  })

  test('WEBAUTHN-UI-005: 削除ボタンの押下で本人確認（メールOTP手段）を挟んでから削除する', async ({ page }) => {
    await page.addInitScript(() => {
      // eslint-disable-next-line @typescript-eslint/no-explicit-any, @typescript-eslint/no-extraneous-class
      ;(window as any).PublicKeyCredential = class {}
    })
    await mockSecurityApis(page)
    // 資格情報を 1 件返す（mockSecurityApis より後に登録 = 後着優先）
    await page.route('**/api/v1/auth/webauthn/credentials**', async (route) => {
      if (route.request().method() === 'DELETE') {
        await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ data: { message: 'OK' } }) })
        return
      }
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          data: [{ id: 7, credentialId: 'cred-7', deviceName: 'E2E 端末', aaguid: '', lastUsedAt: null, createdAt: '2026-03-01T10:00:00Z' }],
        }),
      })
    })
    await mockPasskeyManageReauth(page, 'EMAIL_OTP')

    await page.goto('/settings/security')
    await waitForHydration(page)
    await page.locator('button:has(.pi-trash)').first().click()

    // SNS ログインのみの利用者: メールOTP を送って 6 桁を入力する
    const reauthDialog = page.getByRole('dialog', { name: '本人確認', exact: true })
    await expect(reauthDialog).toBeVisible({ timeout: 5_000 })
    await expect(reauthDialog.locator('#passkeyReauthPassword'), 'メールOTP 手段ではパスワード欄を出さない').toHaveCount(0)
    const deleted = page.waitForRequest(
      (req) => req.method() === 'DELETE' && req.url().includes('/api/v1/auth/webauthn/credentials/7'),
    )
    await reauthDialog.locator('[data-testid="passkey-reauth-otp"]').click()
    await page.keyboard.type('123456')
    await reauthDialog.getByRole('button', { name: '本人確認する' }).click()

    await deleted
  })
})

test.describe('SET-006〜008: セキュリティ設定', () => {
  test('SET-006: セキュリティページが表示される', async ({ page }) => {
    await mockSecurityApis(page)
    await page.goto('/settings/security')
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: 'セキュリティ', exact: true })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('SET-007: セッション一覧が表示される', async ({ page }) => {
    await mockSecurityApis(page)
    await page.goto('/settings/security')
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: 'セキュリティ', exact: true })).toBeVisible({
      timeout: 10_000,
    })
    // parseUserAgent(REAL_UA) → browser='Chrome', os='Windows'
    // deviceLabel: t('settings.security.session.device_label', { os: 'Windows', browser: 'Chrome' })
    //   = 'Windows の Chrome'（ja/settings.json: "device_label": "{os} の {browser}"）
    await expect(page.getByText('Windows の Chrome')).toBeVisible({ timeout: 10_000 })
    await expect(page.getByText('現在')).toBeVisible({ timeout: 5_000 })
  })

  test('SET-008: 2FAセットアップボタンが表示される', async ({ page }) => {
    await mockSecurityApis(page)
    await page.goto('/settings/security')
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: 'セキュリティ', exact: true })).toBeVisible({
      timeout: 10_000,
    })
    await expect(page.getByRole('button', { name: '2FAをセットアップ' })).toBeVisible({
      timeout: 10_000,
    })
  })
})

test.describe('未解析セッションのモバイル折返し', () => {
  const longUa = `UnknownDevice-${'x'.repeat(260)} session detail with spaces`
  for (const width of [360, 390, 1280]) {
    for (const path of ['/settings/security', '/settings/account']) {
      test(`${path} ${width}pxで全文と操作領域を画面内に保つ`, async ({ page }) => {
        await page.setViewportSize({ width, height: 900 })
        await mockSecurityApis(page)
        let revoked = 0
        await page.route('**/api/v1/auth/sessions**', async route => {
          if (route.request().method() === 'DELETE') {
            expect(route.request().url()).toMatch(/\/auth\/sessions\/2$/)
            revoked++
            await route.fulfill({ json: { data: {} } })
            return
          }
          await route.fulfill({ json: { data: [
            ...MOCK_SESSIONS.data,
            { ...MOCK_SESSIONS.data[0], id: 2, userAgent: longUa, current: false },
            { ...MOCK_SESSIONS.data[0], id: 3, userAgent: null, current: true },
          ] } })
        })
        await page.route('**/api/v1/users/me/login-history**', route => route.fulfill({ json: {
          data: [{ id: 1, eventType: 'LOGIN_SUCCESS', method: 'PASSWORD', userAgent: longUa,
            ipAddress: '192.0.2.3', createdAt: '2026-10-17T03:45:00Z' }],
          meta: { hasNext: false, nextCursor: null },
        } }))
        await page.goto(path)
        await waitForHydration(page)
        const label = page.getByText(longUa, { exact: true }).first()
        await expect(label).toBeVisible()
        await expect(page.getByText(/^Windows の Chrome/)).toBeVisible()
        const current = page.getByText(/^Windows の Chrome/).locator('../..')
        await expect(current.getByText('現在', { exact: true })).toBeVisible()
        await expect(current.getByRole('button')).toHaveCount(0)
        await expect(page.getByText(/^不明なデバイス/)).toBeVisible()
        const row = label.locator('../..')
        const revoke = row.getByRole('button')
        await expect(revoke).toBeVisible()
        const box = await revoke.boundingBox()
        expect(box).not.toBeNull()
        expect(box!.width).toBeGreaterThanOrEqual(44)
        expect(box!.height).toBeGreaterThanOrEqual(44)
        expect(box!.x).toBeGreaterThanOrEqual(0)
        expect(box!.x + box!.width).toBeLessThanOrEqual(width)
        const bulk = await page.getByRole('button', { name: '全てログアウト', exact: true }).boundingBox()
        expect(bulk).not.toBeNull()
        expect(bulk!.width).toBeGreaterThanOrEqual(44)
        expect(bulk!.height).toBeGreaterThanOrEqual(44)
        expect(bulk!.x + bulk!.width).toBeLessThanOrEqual(width)
        const textLayout = await label.evaluate(el => {
          const style = getComputedStyle(el)
          const range = document.createRange()
          range.selectNodeContents(el)
          return { text: el.textContent, height: el.getBoundingClientRect().height,
            lineHeight: parseFloat(style.lineHeight),
            rects: [...range.getClientRects()].map(rect => ({ left: rect.left, right: rect.right })),
            clamp: style.webkitLineClamp }
        })
        expect(textLayout.text).toContain(longUa)
        expect(textLayout.clamp).not.toBe('1')
        if (width < 768) expect(textLayout.height).toBeGreaterThan(textLayout.lineHeight)
        expect(textLayout.rects.every(rect => rect.left >= 0 && rect.right <= width)).toBe(true)
        if (path.endsWith('account')) {
          const historyUa = page.getByText(longUa, { exact: true }).last()
          expect(await historyUa.evaluate(el => getComputedStyle(el).webkitLineClamp)).toBe('1')
          const historyDate = page.getByText('2026/10/17 12:45', { exact: true })
          await expect(historyDate).toBeVisible()
          const dateBox = await historyDate.boundingBox()
          expect(dateBox!.x + dateBox!.width).toBeLessThanOrEqual(width)
        }
        expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)).toBeLessThanOrEqual(0)
        await revoke.click()
        await expect.poll(() => revoked).toBe(1)
        await expect(page.getByText(longUa, { exact: true })).toHaveCount(path.endsWith('account') ? 1 : 0)
      })
    }
  }
})
