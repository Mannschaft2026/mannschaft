import { test, expect, type Page, type Locator } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'

/**
 * CMP-261231-2018: 通知一覧の本文が PC 幅で1行に省略され、件名などが読めない不具合。
 *
 * 実画面の実ルート /notifications を開いて実ブラウザのレイアウトで測る（jsdom では幅を測れない）。
 * BE は不要で、API は page.route でモックする（認証は localStorage の currentUser と /auth/refresh のモック）。
 */

test.use({ storageState: { cookies: [], origins: [] } })

const SENDER = 'あ'.repeat(96) + '名前末尾'
const SUBJECT = '件'.repeat(195) + '件名の末尾'
const BODY_LONG = `${SENDER}さんから「${SUBJECT}」が届きました`
const BODY_NOSPACE = 'abcdefghij'.repeat(100)

function row(body: string) {
  return {
    id: 1, notificationType: 'GENERAL', priority: 'NORMAL', title: '通知の件名テスト', body,
    sourceType: 'SYSTEM', sourceId: null, scopeType: 'PERSONAL', scopeId: null, scopeName: null,
    actionUrl: null, actor: null, isRead: false, readAt: null, snoozedUntil: null,
    createdAt: '2026-12-31T09:00:00', isConfirmed: null,
  }
}

/** 認証と API モックを仕込んで通知一覧を開く。返り値は GET 以外で呼ばれた API の記録。 */
async function openList(page: Page, body: string): Promise<string[]> {
  const writes: string[] = []
  await page.addInitScript(() => {
    localStorage.setItem('currentUser', JSON.stringify({
      id: 1, email: 'user@example.com', fullName: '利用 者', profileImageUrl: null, timezone: 'Asia/Tokyo', locale: 'ja',
    }))
    localStorage.setItem('tokenExpiresAt', String(Date.now() + 3600_000))
  })
  const ok = (data: unknown, extra: object = {}) => ({
    status: 200, contentType: 'application/json', body: JSON.stringify({ data, ...extra }),
  })
  await page.route('**/api/v1/**', async (route) => {
    const p = new URL(route.request().url()).pathname.replace(/^\/api\/v1/, '')
    const method = route.request().method()
    if (method === 'OPTIONS') return route.fulfill({ status: 204 })
    if (p === '/auth/refresh') return route.fulfill(ok({ accessToken: 'a.' + btoa(JSON.stringify({ exp: 4102444800 })) + '.c', refreshToken: 'r', expiresIn: 3600 }))
    if (method !== 'GET') {
      writes.push(`${method} ${p}`)
      return route.fulfill(ok({}))
    }
    if (p === '/notifications') return route.fulfill(ok([row(body)], { meta: { total: 1, page: 0, size: 20, totalPages: 1 } }))
    return route.fulfill(ok([]))
  })
  await page.goto('/notifications', { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  await expect(page.locator('[data-notification-id="1"]')).toBeVisible({ timeout: 30_000 })
  return writes
}

function bodyOf(page: Page, body: string): Locator {
  return page.locator('[data-notification-id="1"] p', { hasText: body })
}

/** 本文が省略されず、末尾の1文字まで本文の枠と画面の内側に描かれている。 */
async function expectFullyShown(el: Locator, width: number) {
  await el.scrollIntoViewIfNeeded()
  const m = await el.evaluate((n) => {
    const text = n.firstChild as Text
    const value = text.textContent!.trimEnd()
    const range = document.createRange()
    range.setStart(text, value.length - 1)
    range.setEnd(text, value.length)
    const last = range.getBoundingClientRect()
    const box = n.getBoundingClientRect()
    return {
      scrollWidth: n.scrollWidth, clientWidth: n.clientWidth,
      scrollHeight: n.scrollHeight, clientHeight: n.clientHeight,
      textOverflow: getComputedStyle(n).textOverflow,
      lastWidth: last.width, lastRight: last.right, lastBottom: last.bottom,
      right: box.right, bottom: box.bottom,
    }
  })
  expect(m.scrollWidth, '本文が横に切れている').toBeLessThanOrEqual(m.clientWidth)
  expect(m.scrollHeight, '本文が縦に切れている').toBeLessThanOrEqual(m.clientHeight)
  expect(m.textOverflow).not.toBe('ellipsis')
  expect(m.lastWidth, '末尾の文字が描かれていない').toBeGreaterThan(0)
  expect(m.lastRight, '末尾の文字が本文の枠外').toBeLessThanOrEqual(m.right + 0.5)
  expect(m.lastBottom, '末尾の文字が本文の枠外').toBeLessThanOrEqual(m.bottom + 0.5)
  expect(m.lastRight, '末尾の文字が画面外').toBeLessThanOrEqual(width)
}

test.describe('CMP-261231-2018 通知一覧の本文の折り返し', () => {
  test('AC-1: 1280px で名前100字＋件名200字を含む本文が省略されず全文見える', async ({ page }) => {
    expect(SENDER).toHaveLength(100)
    expect(SUBJECT).toHaveLength(200)
    await page.setViewportSize({ width: 1280, height: 900 })
    await openList(page, BODY_LONG)
    const body = bodyOf(page, BODY_LONG)
    await expect(body).toHaveText(BODY_LONG)
    await expectFullyShown(body, 1280)
  })

  for (const width of [1280, 640, 360]) {
    test(`AC-2: ${width}px で区切りの無い1000字でもはみ出さず、スヌーズ・既読ボタンが押せる`, async ({ page }) => {
      await page.setViewportSize({ width, height: 900 })
      const writes = await openList(page, BODY_NOSPACE)
      const item = page.locator('[data-notification-id="1"]')
      await expectFullyShown(bodyOf(page, BODY_NOSPACE), width)

      const overflow = await item.evaluate((n) => ({
        page: document.documentElement.scrollWidth,
        rowScroll: n.scrollWidth, rowClient: n.clientWidth, rowRight: n.getBoundingClientRect().right,
      }))
      expect(overflow.page, 'ページが横にはみ出している').toBeLessThanOrEqual(width)
      expect(overflow.rowScroll, '行が横にはみ出している').toBeLessThanOrEqual(overflow.rowClient)
      expect(overflow.rowRight, '行が画面外にはみ出している').toBeLessThanOrEqual(width)

      const snooze = item.getByRole('button', { name: 'スヌーズ' })
      const read = item.getByRole('button', { name: '既読にする' })
      for (const button of [snooze, read]) {
        await button.scrollIntoViewIfNeeded()
        const b = (await button.boundingBox())!
        expect(b.x).toBeGreaterThanOrEqual(0)
        expect(b.x + b.width, 'ボタンが画面外').toBeLessThanOrEqual(width)
      }
      await snooze.click()
      await expect(page.getByRole('menuitem').first()).toBeVisible()
      await page.keyboard.press('Escape')
      await expect(page.getByRole('menuitem')).toHaveCount(0)
      await read.click()
      await expect.poll(() => writes.some((w) => w.includes('/notifications/1/read'))).toBe(true)
    })
  }
})
