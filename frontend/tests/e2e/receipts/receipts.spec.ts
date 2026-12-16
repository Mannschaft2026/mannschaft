import { test, expect } from '@playwright/test'
import { readFile } from 'node:fs/promises'
import { waitForHydration } from '../helpers/wait'

const PDF_BYTES = '%PDF-1.4 test'

const REISSUE_PREVIEW = {
  reissueSourceId: 1,
  reissueSourceReceiptNumber: 'REC-2026-0001',
  receiptNumber: 'REC-2026-0003',
  recipientName: '山田 太郎',
  issuerName: '領収書試験組織',
  paymentDate: '2026-04-01',
  description: '月会費',
  amount: 10000,
  taxRate: 10,
  taxAmount: 909,
  amountExclTax: 9091,
}

const MOCK_RECEIPTS = [
  {
    id: 1,
    receiptNumber: 'REC-2026-0001',
    recipientName: '山田 太郎',
    amount: 10000,
    description: '月会費',
    notes: '',
    status: 'ISSUED',
    isVoided: true,
    issuedAt: '2026-04-01T10:00:00Z',
    createdAt: '2026-04-01T10:00:00Z',
  },
  {
    id: 2,
    receiptNumber: 'REC-2026-0002',
    recipientName: '田中 花子',
    amount: 5000,
    description: 'ユニフォーム代',
    notes: '',
    status: 'DRAFT',
    isVoided: false,
    issuedAt: null,
    createdAt: '2026-04-10T09:00:00Z',
  },
]

test.describe('RECEIPT-001〜005: 領収書発行', () => {
  test.beforeEach(async ({ page }) => {
    // モックE2Eでも画面が前提とする認証済み管理者・組織スコープを復元する。
    await page.addInitScript(() => {
      localStorage.setItem(
        'currentUser',
        JSON.stringify({
          id: 1,
          email: 'receipt-admin@example.invalid',
          displayName: '領収書管理者',
          // 無効化は所属ADMIN限定（CMP-260902-1017）。表示可否は /me/permissions だけで決まり、systemRole は画面の判定に使わない。既定は兼任なしの組織ADMIN。
          systemRole: new URLSearchParams(location.search).get('receiptTestSystemRole') ?? 'USER',
          // テスト単位でクエリから明示する。addInitScript の登録順には依存しない。
          timezone: new URLSearchParams(location.search).get('receiptTestTimezone') ?? 'Asia/Tokyo',
          locale: 'ja',
        }),
      )
      localStorage.setItem('tokenExpiresAt', String(Date.now() + 60 * 60 * 1000))
      localStorage.setItem(
        'currentScope',
        JSON.stringify({
          type: 'organization',
          id: '1',
          name: '領収書試験組織',
        }),
      )
    })
    // 管理系 API のベースモック
    await page.route('**/api/v1/admin/receipts/description-suggestions**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: [] }),
      })
    })
    await page.route('**/api/v1/me/organizations', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          data: [
            { id: '1', slug: 'receipt-test-org', name: '領収書試験組織', role: 'ADMIN' },
            { id: '2', slug: 'receipt-test-org-2', name: '切替先組織', role: 'ADMIN' },
          ],
        }),
      })
    })
    // 画面は所属一覧の slug で権限 API（/me/permissions）を確かめてから一覧を取得する（CMP-261208-1107）。
    // 組織 ADMIN（scopeAdmin=true）として、一覧の閲覧と無効化ボタンの前提を作る（CMP-260902-1017）。
    await page.route('**/api/v1/organizations/*/me/permissions', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          data: { roleName: 'ADMIN', permissions: ['RECEIPT_MANAGE'], scopeAdmin: true, canGrantAdminOnly: true, scopeAdminOrDeputy: true },
        }),
      })
    })
    // 異常系で useErrorHandler が送る静かなエラー報告をこのモックE2E内で完結させる。
    await page.route('**/api/v1/error-reports', async (route) => {
      await route.fulfill({
        status: 201,
        contentType: 'application/json',
        body: JSON.stringify({ data: {} }),
      })
    })
  })

  test('RECEIPT-001: 領収書管理ページが表示される', async ({ page }) => {
    await page.route('**/api/v1/admin/receipts**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: [], meta: { total: 0 } }),
      })
    })

    await page.goto('/admin/receipts')
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: '領収書管理' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('RECEIPT-002: 領収書一覧の取得と表示（GET）', async ({ page }) => {
    let getCalled = false
    await page.route('**/api/v1/admin/receipts**', async (route) => {
      if (route.request().method() === 'GET') {
        getCalled = true
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ data: MOCK_RECEIPTS, meta: { total: 2 } }),
        })
      } else {
        await route.continue()
      }
    })

    await page.goto('/admin/receipts')
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: '領収書管理' })).toBeVisible({
      timeout: 10_000,
    })
    await expect(page.getByText('山田 太郎')).toBeVisible({ timeout: 5_000 })
    await expect(page.getByText('田中 花子')).toBeVisible()
    await expect(page.getByText('REC-2026-0001')).toBeVisible()
    expect(getCalled).toBe(true)
  })

  test('RECEIPT-003: 領収書を発行できる（POST）', async ({ page }) => {
    let createCalled = false
    await page.route('**/api/v1/admin/receipts**', async (route) => {
      const method = route.request().method()
      if (method === 'GET') {
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ data: [], meta: { total: 0 } }),
        })
      } else if (method === 'POST') {
        createCalled = true
        await route.fulfill({
          status: 201,
          contentType: 'application/json',
          body: JSON.stringify({ data: MOCK_RECEIPTS[0] }),
        })
      } else {
        await route.continue()
      }
    })

    await page.goto('/admin/receipts')
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: '領収書管理' })).toBeVisible({
      timeout: 10_000,
    })

    // 「新規発行」ボタンをクリック
    await page.getByRole('button', { name: '新規発行' }).click()

    // ダイアログが開く
    await expect(page.getByText('領収書を発行')).toBeVisible({ timeout: 5_000 })

    // フォーム入力
    await page.getByPlaceholder('例: 山田 太郎').fill('テスト 発行')
    await page.getByPlaceholder('例: 10000').fill('5000')
    await page.getByPlaceholder('例: 月会費').fill('テスト会費')

    // 発行ボタンをクリック
    await page.getByRole('button', { name: '発行する' }).click()

    expect(createCalled).toBe(true)
  })

  test('登録受領者の候補を編集し、失敗した発行を同じIDで再試行する', async ({ page }) => {
    const requests: Record<string, unknown>[] = []
    let defaultsCalls = 0
    await page.route('**/api/v1/organizations/receipt-test-org/members**', route => route.fulfill({ json: { data: [{ userId: 42, displayName: '受領者', roleName: 'MEMBER' }], meta: { totalPages: 1 } } }))
    await page.route('**/api/v1/admin/receipts**', async (route) => {
      const url = route.request().url()
      if (url.includes('/recipient-defaults')) {
        defaultsCalls++
        return route.fulfill(defaultsCalls === 1 ? { status: 500, json: {} } : { json: { data: { recipientName: '記憶された名前', recipientPostalCode: '123', recipientAddress: '住所' } } })
      }
      if (url.includes('/manual-issue')) {
        requests.push(route.request().postDataJSON())
        return route.fulfill(requests.length === 1 ? { status: 500, json: {} } : { status: 201, json: { data: MOCK_RECEIPTS[0] } })
      }
      return route.fulfill({ json: { data: [], meta: { total: 0 } } })
    })
    await page.goto('/admin/receipts')
    await waitForHydration(page)
    await page.getByTestId('receipt-issue-button').click()
    await expect(page.getByTestId('recipient-select').locator('option')).toHaveCount(2)
    await page.getByTestId('recipient-select').selectOption('42')
    await expect(page.getByText('候補を取得できませんでした')).toBeVisible()
    await page.getByRole('button', { name: '再試行' }).click()
    await expect(page.getByTestId('recipient-name')).toHaveValue('記憶された名前')
    await page.getByTestId('recipient-postal-code').fill('')
    await page.getByPlaceholder('例: 10000').fill('5000')
    await page.getByTestId('issue-submit').click()
    await expect.poll(() => requests.length).toBe(1)
    await page.getByTestId('issue-submit').click()
    await expect.poll(() => requests.length).toBe(2)
    expect(requests[0]).toMatchObject({ recipientUserId: 42, recipientPostalCode: '', amount: 5000 })
    expect(requests[0]?.requestId).toBe(requests[1]?.requestId)
  })

  test('候補取得中の手入力を遅い応答が上書きしない', async ({ page }) => {
    let release!: () => void
    const pending = new Promise<void>(resolve => { release = resolve })
    let requested = false
    let completed!: () => void
    const responseCompleted = new Promise<void>(resolve => { completed = resolve })
    await page.route('**/api/v1/organizations/receipt-test-org/members**', route => route.fulfill({ json: { data: [{ userId: 42, displayName: '受領者', roleName: 'MEMBER' }], meta: { totalPages: 1 } } }))
    await page.route('**/api/v1/admin/receipts**', async (route) => {
      if (route.request().url().includes('/recipient-defaults')) {
        requested = true
        await pending
        await route.fulfill({ json: { data: { recipientName: '古い候補', recipientPostalCode: null, recipientAddress: null } } })
        completed()
        return
      }
      return route.fulfill({ json: { data: [], meta: { total: 0 } } })
    })
    await page.goto('/admin/receipts')
    await waitForHydration(page)
    await page.getByTestId('receipt-issue-button').click()
    await expect(page.getByTestId('recipient-select').locator('option')).toHaveCount(2)
    await page.getByTestId('recipient-select').selectOption('42')
    await expect.poll(() => requested).toBe(true)
    await page.getByTestId('recipient-name').fill('手入力')
    release()
    await responseCompleted
    await expect(page.getByTestId('recipient-name')).toHaveValue('手入力')
  })

  test('RECEIPT-004: 領収書をダウンロードできる（GET /pdf）— クリックでPDF実体を保存すること', async ({
    page,
  }) => {
    let pdfCalled = false
    await page.route('**/api/v1/admin/receipts**', async (route) => {
      const url = route.request().url()
      const method = route.request().method()
      if (url.includes('/pdf') && method === 'GET') {
        pdfCalled = true
        await route.fulfill({
          status: 200,
          contentType: 'application/pdf',
          body: PDF_BYTES,
        })
      } else if (method === 'GET') {
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ data: MOCK_RECEIPTS, meta: { total: 2 } }),
        })
      } else {
        await route.continue()
      }
    })

    await page.goto('/admin/receipts')
    await waitForHydration(page)

    await expect(page.getByText('山田 太郎')).toBeVisible({ timeout: 10_000 })

    // PDF ダウンロードボタンのクリック自身が download を発火し、返却バイトを保存する。
    const downloadPromise = page.waitForEvent('download')
    await page.locator('.pi-file-pdf').first().click({ timeout: 5_000 })
    const download = await downloadPromise
    expect(download.suggestedFilename()).toBe('receipt_1.pdf')
    const savedPath = await download.path()
    expect(savedPath).not.toBeNull()
    expect(await readFile(savedPath!)).toEqual(Buffer.from(PDF_BYTES))
    expect(pdfCalled).toBe(true)
  })

  test('RECEIPT-005: 領収書を無効化できる（POST /void）', async ({ page }) => {
    let voidCalled = false
    await page.route('**/api/v1/admin/receipts**', async (route) => {
      const url = route.request().url()
      const method = route.request().method()
      if (url.includes('/void') && method === 'POST') {
        voidCalled = true
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ data: { ...MOCK_RECEIPTS[0], status: 'VOIDED' } }),
        })
      } else if (method === 'GET') {
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ data: MOCK_RECEIPTS, meta: { total: 2 } }),
        })
      } else {
        await route.continue()
      }
    })

    await page.goto('/admin/receipts')
    await waitForHydration(page)

    await expect(page.getByText('山田 太郎')).toBeVisible({ timeout: 10_000 })

    // 通常UIどおり、理由を入力して確認ダイアログから無効化する。
    await page.getByRole('button', { name: '無効化' }).first().click()
    const dialog = page.getByRole('dialog', { name: '領収書を無効化' })
    await dialog.getByPlaceholder('例: 金額誤りのため').fill('試験用の無効化理由')
    await dialog.getByRole('button', { name: '無効化する' }).click()

    await expect.poll(() => voidCalled).toBe(true)
  })

  test('RECEIPT-005b: SYSTEM_ADMIN 資格だけ（BE が管理権限を返さない）なら一覧も無効化ボタンも出さない（CMP-260902-1017）', async ({ page }) => {
    let listRequested = false
    await page.route('**/api/v1/admin/receipts**', async (route) => {
      listRequested = true
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: MOCK_RECEIPTS, meta: { total: 2 } }),
      })
    })
    // 後から登録したルートが優先される。BE の getRoleName は SYSTEM_ADMIN を返し、スコープ ADMIN 割当は無い
    await page.route('**/api/v1/organizations/*/me/permissions', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: { roleName: 'SYSTEM_ADMIN', permissions: [], scopeAdmin: false } }),
      })
    })

    await page.goto('/admin/receipts?receiptTestSystemRole=SYSTEM_ADMIN')
    await waitForHydration(page)

    await expect(page.getByTestId('receipt-forbidden')).toBeVisible({ timeout: 10_000 })
    await expect(page.getByText('山田 太郎')).toHaveCount(0)
    await expect(page.getByRole('button', { name: '無効化' })).toHaveCount(0)
    expect(listRequested).toBe(false)
  })

  test('RECEIPT-005c: SYSTEM_ADMIN と同スコープ ADMIN の兼任は BE の判定（scopeAdmin=true）どおり無効化ボタンを出す（CMP-260902-1017）', async ({ page }) => {
    await page.route('**/api/v1/admin/receipts**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: MOCK_RECEIPTS, meta: { total: 2 } }),
      })
    })
    await page.route('**/api/v1/organizations/*/me/permissions', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: { roleName: 'SYSTEM_ADMIN', permissions: [], scopeAdmin: true } }),
      })
    })

    await page.goto('/admin/receipts?receiptTestSystemRole=SYSTEM_ADMIN')
    await waitForHydration(page)

    await expect(page.getByText('山田 太郎')).toBeVisible({ timeout: 10_000 })
    await expect(page.getByRole('button', { name: '無効化' }).first()).toBeVisible()
  })

  test('RECEIPT-006: 無効化済み領収書だけ再発行プレビューを表示し、発行しない', async ({
    page,
  }) => {
    let reissueCalled = false
    let otherPostCalled = false
    await page.route('**/api/v1/admin/receipts**', async (route) => {
      const url = route.request().url()
      if (url.includes('/reissue') && route.request().method() === 'POST') {
        reissueCalled = true
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({
            data: {
              ...REISSUE_PREVIEW,
            },
          }),
        })
      } else if (route.request().method() === 'GET') {
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ data: MOCK_RECEIPTS, meta: { total: 2 } }),
        })
      } else {
        if (route.request().method() === 'POST') otherPostCalled = true
        await route.continue()
      }
    })

    await page.goto('/admin/receipts')
    await waitForHydration(page)
    await expect(page.getByText('山田 太郎')).toBeVisible({ timeout: 10_000 })
    await expect(page.getByRole('button', { name: '再発行プレビュー', exact: true })).toHaveCount(1)
    await page.getByRole('button', { name: '再発行プレビュー', exact: true }).click()
    const dialog = page.getByRole('dialog', { name: '再発行プレビュー' })
    await expect(dialog).toContainText('REC-2026-0001')
    await expect(dialog).toContainText('REC-2026-0003')
    expect(reissueCalled).toBe(true)
    expect(otherPostCalled).toBe(false)
  })

  for (const [name, status, contentType, body] of [
    ['空PDF', 200, 'application/pdf', ''],
    ['非PDF', 200, 'application/json', JSON.stringify({ error: 'not a pdf' })],
    ['API失敗', 500, 'application/json', JSON.stringify({ error: 'failed' })],
  ] as const) {
    test(`RECEIPT-007: ${name}では保存も成功表示もしない`, async ({ page }) => {
      let downloadCount = 0
      let pdfResponseCount = 0
      page.on('download', () => {
        downloadCount += 1
      })
      await page.route('**/api/v1/admin/receipts**', async (route) => {
        if (route.request().url().includes('/pdf')) {
          await route.fulfill({ status, contentType, body })
          pdfResponseCount += 1
          return
        }
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ data: MOCK_RECEIPTS, meta: { total: 2 } }),
        })
      })

      await page.goto('/admin/receipts')
      await waitForHydration(page)
      await expect(page.getByText('山田 太郎')).toBeVisible()
      await page.locator('.pi-file-pdf').first().click()
      await expect.poll(() => pdfResponseCount).toBe(1)
      await expect(page.getByText('エラーが発生しました').last()).toBeVisible()

      expect(downloadCount).toBe(0)
      await expect(page.getByText('PDFの保存を開始しました')).toHaveCount(0)
    })
  }

  test('RECEIPT-008: 空のプレビュー応答後は再試行でだけダイアログを開く', async ({ page }) => {
    let attempts = 0
    await page.route('**/api/v1/admin/receipts**', async (route) => {
      if (route.request().url().includes('/reissue')) {
        attempts += 1
        await route.fulfill(
          attempts === 1
            ? {
                status: 200,
                contentType: 'application/json',
                body: JSON.stringify({ data: {} }),
              }
            : {
                status: 200,
                contentType: 'application/json',
                body: JSON.stringify({ data: REISSUE_PREVIEW }),
              },
        )
        return
      }
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: MOCK_RECEIPTS, meta: { total: 2 } }),
      })
    })

    await page.goto('/admin/receipts')
    await waitForHydration(page)
    const preview = page.getByRole('button', { name: '再発行プレビュー', exact: true })
    await preview.click()
    await expect(page.getByRole('dialog', { name: '再発行プレビュー' })).toHaveCount(0)
    await preview.click()
    await expect(page.getByRole('dialog', { name: '再発行プレビュー' })).toContainText(
      'REC-2026-0003',
    )
    expect(attempts).toBe(2)
  })

  test('RECEIPT-008a: DRAFT由来で元番号がnullでも有効なプレビューを表示する', async ({ page }) => {
    await page.route('**/api/v1/admin/receipts**', async (route) => {
      if (route.request().url().includes('/reissue')) {
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({
            data: { ...REISSUE_PREVIEW, reissueSourceReceiptNumber: null },
          }),
        })
        return
      }
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: MOCK_RECEIPTS, meta: { total: 2 } }),
      })
    })

    await page.goto('/admin/receipts')
    await waitForHydration(page)
    await page.getByRole('button', { name: '再発行プレビュー', exact: true }).click()
    await expect(page.getByRole('dialog', { name: '再発行プレビュー' })).toContainText(
      'REC-2026-0003',
    )
  })

  test('RECEIPT-009: 連打は1リクエストだけ送り、スコープ切替後の遅延応答は表示しない', async ({
    page,
  }) => {
    let reissueCalls = 0
    let org2ListLoaded = false
    let releasePreview: (() => void) | undefined
    const previewStarted = new Promise<void>((resolve) => {
      releasePreview = resolve
    })
    await page.route('**/api/v1/admin/receipts**', async (route) => {
      if (route.request().url().includes('/reissue')) {
        reissueCalls += 1
        await previewStarted
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ data: REISSUE_PREVIEW }),
        })
        return
      }
      if (route.request().url().includes('scopeId=2')) org2ListLoaded = true
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: MOCK_RECEIPTS, meta: { total: 2 } }),
      })
    })

    await page.goto('/admin/receipts')
    await waitForHydration(page)
    const preview = page.getByRole('button', { name: '再発行プレビュー', exact: true })
    await preview.click()
    await expect(preview).toBeDisabled()
    await preview.click({ force: true })
    await page.evaluate(() => {
      type ScopeStore = { setOrganizationScope: (id: string, name: string) => void }
      type VueApp = {
        config: { globalProperties: { $pinia: { _s: Map<string, ScopeStore> } } }
      }
      const root = document.querySelector('#__nuxt') as
        | (HTMLElement & { __vue_app__?: VueApp })
        | null
      const scopeStore = root?.__vue_app__?.config.globalProperties.$pinia._s.get('scope')
      if (!scopeStore) throw new Error('scope store が見つかりません')
      scopeStore.setOrganizationScope('2', '切替先組織')
    })
    releasePreview?.()

    expect(reissueCalls).toBe(1)
    await expect.poll(() => org2ListLoaded).toBe(true)
    await expect(page).toHaveURL(/\/admin\/receipts(?:\?.*)?$/)
    await expect(page.getByText('山田 太郎')).toBeVisible()
    await expect(page.getByRole('dialog', { name: '再発行プレビュー' })).toHaveCount(0)
  })

  test('RECEIPT-010: ブラウザとプロフィールTZが異なっても支払LocalDateを前日にしない', async ({
    page,
  }) => {
    await page.route('**/api/v1/admin/receipts**', async (route) => {
      if (route.request().url().includes('/reissue')) {
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ data: REISSUE_PREVIEW }),
        })
        return
      }
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: MOCK_RECEIPTS, meta: { total: 2 } }),
      })
    })

    await page.goto('/admin/receipts?receiptTestTimezone=America%2FLos_Angeles')
    await waitForHydration(page)
    await page.getByRole('button', { name: '再発行プレビュー', exact: true }).click()
    const dialog = page.getByRole('dialog', { name: '再発行プレビュー' })
    await expect(dialog).toContainText('2026/04/01')
    await expect(dialog).not.toContainText('2026/03/31')
  })
})
