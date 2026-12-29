import { test, expect, type Request } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

/**
 * CMP-261127-1119: 画面から下書き保存・公開。API の応答は実 BE のまま使う。
 * 実行前に隔離 FE / BE と廃棄専用 DB を用意し、以下を設定する。
 * BASE_URL
 * API_BASE_URL
 * E2E_JOB_TEAM_SLUG
 * E2E_JOB_ADMIN_EMAIL
 * E2E_JOB_ADMIN_PASSWORD
 * E2E_DISPOSABLE_DB=1
 * npx playwright test --config playwright-cmp-261127-1119.config.ts
 * FE の API 接続先と BE の DB 接続先が専用環境であることを起動時に確認する。
 * 作成求人は失敗時も残るため、実行後は専用 DB を廃棄する。
 */
test('数値チーム ID で下書きを一度だけ保存し、公開できる', async ({ page }) => {
  const base = process.env.BASE_URL
  const apiBase = process.env.API_BASE_URL
  const slug = process.env.E2E_JOB_TEAM_SLUG
  const email = process.env.E2E_JOB_ADMIN_EMAIL
  const password = process.env.E2E_JOB_ADMIN_PASSWORD
  if (process.env.E2E_DISPOSABLE_DB !== '1' || !base || !apiBase || !slug || !email || !password) {
    throw new Error('隔離環境と廃棄専用 DB の設定が必要です')
  }
  for (const url of [base, apiBase]) {
    const parsed = new URL(url)
    if (parsed.protocol !== 'http:' || parsed.hostname !== 'localhost' || !parsed.port ||
        ['3000', '8080', '8082'].includes(parsed.port) || parsed.origin !== url) {
      throw new Error('FE と BE はローカルの隔離環境を指定してください')
    }
  }
  if (base === apiBase) throw new Error('FE と BE は別の専用ポートを指定してください')
  await loginViaApi(page, { email, password }, { apiBaseUrl: apiBase })
  const teamResponse = await page.request.get(`${apiBase}/api/v1/teams/${encodeURIComponent(slug)}`)
  expect(teamResponse.ok()).toBeTruthy()
  const team = (await teamResponse.json()).data as { numericId: number }
  expect(Number.isSafeInteger(team.numericId) && team.numericId > 0).toBeTruthy()
  const permissionResponse = await page.request.get(`${apiBase}/api/v1/teams/${encodeURIComponent(slug)}/me/permissions`)
  expect(permissionResponse.ok()).toBeTruthy()
  expect(((await permissionResponse.json()).data as { roleName: string }).roleName).toBe('ADMIN')

  const title = `E2E求人_${Date.now()}`
  await page.goto(`/teams/${encodeURIComponent(slug)}/jobs/new`)
  await waitForHydration(page)
  await expect(page.getByRole('heading', { name: '新規求人作成' })).toBeVisible()
  await page.locator('#job-title').fill(title)
  await page.locator('#job-description').fill('下書き保存と公開の実機検証')
  await page.locator('#job-address').fill('実機検証会場')
  await page.locator('#job-base-reward').pressSequentially('5000')

  const posts: Request[] = []
  page.on('request', (request) => {
    if (request.method() === 'POST' && new URL(request.url()).pathname === '/api/v1/jobs') posts.push(request)
  })
  const created = page.waitForResponse(response =>
    response.request().method() === 'POST' && new URL(response.url()).pathname === '/api/v1/jobs',
  )
  await page.getByRole('button', { name: '下書き保存' }).dblclick()
  const response = await created
  expect(response.status()).toBe(201)
  const body = (await response.json()).data as { id: number, status: string }
  expect(body.status).toBe('DRAFT')
  expect(body.id).toBeGreaterThan(0)
  expect(posts).toHaveLength(1)
  expect(posts[0]!.postDataJSON().teamId).toBe(team.numericId)
  console.log(`作成求人 ID: ${body.id}（廃棄専用 DB）`)

  await page.waitForURL(`**/teams/${encodeURIComponent(slug)}/jobs/${body.id}`)
  await expect(page.getByRole('heading', { name: title })).toBeVisible()
  await expect(page.getByText('下書き').first()).toBeVisible()
  const published = page.waitForResponse(response =>
    response.request().method() === 'POST' && new URL(response.url()).pathname === `/api/v1/jobs/${body.id}/publish`,
  )
  await page.getByRole('button', { name: '公開する' }).click()
  const publishResponse = await published
  expect(publishResponse.status()).toBe(200)
  const publishedJob = (await publishResponse.json()).data as { id: number, status: string }
  expect(publishedJob).toMatchObject({ id: body.id, status: 'OPEN' })
  await expect(page.getByText('募集中').first()).toBeVisible()
  const reloaded = page.waitForResponse(response =>
    response.request().method() === 'GET' && new URL(response.url()).pathname === `/api/v1/jobs/${body.id}`,
  )
  await page.reload()
  await waitForHydration(page)
  const reloadResponse = await reloaded
  expect(reloadResponse.status()).toBe(200)
  const reloadedJob = (await reloadResponse.json()).data as { id: number, status: string }
  expect(reloadedJob).toMatchObject({ id: body.id, status: 'OPEN' })
  await expect(page.getByRole('heading', { name: title })).toBeVisible()
  await expect(page.getByText('募集中').first()).toBeVisible()
  expect(posts).toHaveLength(1)
})
