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
          systemRole: 'SYSTEM_ADMIN',
          timezone: 'Asia/Tokyo',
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
          data: [{ id: '1', slug: 'receipt-test-org', name: '領収書試験組織', role: 'ADMIN' }],
        }),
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

    // 無効化ボタンをクリック（最初の行）
    await page.getByRole('button', { name: '無効化' }).first().click()

    expect(voidCalled).toBe(true)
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
      page.on('download', () => {
        downloadCount += 1
      })
      await page.route('**/api/v1/admin/receipts**', async (route) => {
        if (route.request().url().includes('/pdf')) {
          await route.fulfill({ status, contentType, body })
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
      await page.waitForTimeout(250)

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
    await page.evaluate(() => {
      const app = document.querySelector('#__nuxt')?.__vue_app__
      const pinia = app?.config.globalProperties.$pinia
      pinia._s.get('scope').setOrganizationScope('2', '切替先組織')
    })
    releasePreview?.()
    await page.waitForTimeout(250)

    expect(reissueCalls).toBe(1)
    await expect(page.getByRole('dialog', { name: '再発行プレビュー' })).toHaveCount(0)
  })

  test('RECEIPT-010: ブラウザとプロフィールTZが異なっても支払LocalDateを前日にしない', async ({
    page,
  }) => {
    await page.addInitScript(() => {
      const currentUser = JSON.parse(localStorage.getItem('currentUser') ?? '{}')
      localStorage.setItem(
        'currentUser',
        JSON.stringify({ ...currentUser, timezone: 'America/Los_Angeles' }),
      )
    })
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

    await page.goto('/admin/receipts')
    await waitForHydration(page)
    await page.getByRole('button', { name: '再発行プレビュー', exact: true }).click()
    const dialog = page.getByRole('dialog', { name: '再発行プレビュー' })
    await expect(dialog).toContainText('2026/4/1')
    await expect(dialog).not.toContainText('2026/3/31')
  })
})
