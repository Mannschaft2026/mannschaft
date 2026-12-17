import path from 'node:path'
import { rmSync } from 'node:fs'
import { test } from '@playwright/test'
import {
  API, FE, RUN, apiAs, createActor, createTeam, expect, joinAsMember, must, openAs,
  readAssets, responseOf, sql, type Actor,
} from './helpers/n1p1-world'

/**
 * CMP-260903-0658: 実 JWT と実画面で遷移元ガードと認可境界を確認する。
 * UI の対象操作は ADMIN の詳細画面から行う。API は fixture、拒否と状態の確認、後始末のみ。
 * 実行には FE・BE・MySQL・Valkey の専用環境を用意し、以下を明示する:
 * BASE_URL, API_BASE_URL, N1P1_MYSQL_CONTAINER, N1P1_MYSQL_DATABASE,
 * N1P1_VALKEY_CONTAINER, CMP_260903_0658_REAL_DB（DB名と一致）。
 * npx playwright test -c playwright-cmp-260903-0658.config.ts
 * 作成ユーザーは退会、シフト表とチームは削除する。専用 DB 自体も実行後に破棄すること。
 */
test.use({ storageState: { cookies: [], origins: [] } })
test.setTimeout(300_000)

const ledger = path.resolve('tests', 'e2e', '.auth', `cmp0658-${RUN}-assets.json`)
const title = `0658遷移${RUN}`

test('下書きと公開済みの遷移ガード・権限境界', async ({ browser }) => {
  const required = ['BASE_URL', 'API_BASE_URL', 'N1P1_MYSQL_CONTAINER', 'N1P1_MYSQL_DATABASE', 'N1P1_VALKEY_CONTAINER', 'CMP_260903_0658_REAL_DB']
  for (const key of required) expect(process.env[key], `${key} に専用環境を明示`).toBeTruthy()
  for (const address of [FE, API]) {
    const url = new URL(address)
    expect(url.protocol).toBe('http:')
    expect(['localhost', '127.0.0.1']).toContain(url.hostname)
    expect(url.port).toBeTruthy()
    expect(['3000', '8080', '8085']).not.toContain(url.port)
  }
  expect(process.env.CMP_260903_0658_REAL_DB).toBe(process.env.N1P1_MYSQL_DATABASE)
  expect(process.env.N1P1_MYSQL_DATABASE).not.toBe('mannschaft')
  expect(process.env.N1P1_MYSQL_CONTAINER).not.toBe('mannschaft-mysql')
  expect(process.env.N1P1_VALKEY_CONTAINER).not.toBe('mannschaft-valkey')

  const actors: Actor[] = []
  let admin: Actor | undefined
  let scheduleId = 0
  const contexts: Awaited<ReturnType<typeof openAs>>[] = []
  try {
    admin = await createActor('c0658adm'); actors.push(admin)
    const member = await createActor('c0658mem'); actors.push(member)
    const other = await createActor('c0658other'); actors.push(other)
    const team = await createTeam(admin, `0658A${RUN}`, 'PUBLIC', ledger)
    const otherTeam = await createTeam(other, `0658B${RUN}`, 'PUBLIC', ledger)
    await joinAsMember('teams', admin, team.slug, member)
    for (const [actor, slug, role] of [[admin, team.slug, 'ADMIN'], [member, team.slug, 'MEMBER'], [other, otherTeam.slug, 'ADMIN']] as const) {
      const permissions = await must(actor, 'GET', `/api/v1/teams/${slug}/me/permissions`)
      expect(permissions.data.roleName).toBe(role)
    }
    const created = await must(admin, 'POST', `/api/v1/shifts/schedules?teamId=${team.numericId}`, {
      title, startDate: '2027-02-08', endDate: '2027-02-14',
    })
    const createdId: unknown = created.data.id
    expect(typeof createdId === 'number' && Number.isSafeInteger(createdId) && createdId > 0).toBe(true)
    scheduleId = createdId as number
    const state = () => sql(`SELECT status FROM shift_schedules WHERE id=${scheduleId} AND deleted_at IS NULL;`)
    expect(state()).toBe('DRAFT')
    const transition = `/api/v1/shifts/schedules/${scheduleId}/transition?status=`

    // 許可されない旧直行は ADMIN でも拒否され、状態が変わらない。
    const invalid = await apiAs(admin, 'POST', `${transition}ARCHIVED`)
    expect(invalid.status).toBe(409)
    expect(invalid.body.error.code).toBe('SHIFT_012')
    expect(state()).toBe('DRAFT')

    // 非管理者と別チーム ADMIN は正規遷移でも拒否される。
    const denied = await apiAs(member, 'POST', `${transition}COLLECTING`)
    expect(denied.status).toBe(403)
    expect(denied.body.error.code).toBe('COMMON_002')
    const concealed = await apiAs(other, 'POST', `${transition}COLLECTING`)
    expect(concealed.status).toBe(404)
    expect(concealed.body.error.code).toBe('SHIFT_001')
    expect(state()).toBe('DRAFT')
    for (const actor of [member, other]) {
      const session = await openAs(browser, actor); contexts.push(session)
      const detail = responseOf(session.page, new RegExp(`/api/v1/shifts/schedules/${scheduleId}$`))
      await session.page.goto(`${FE}/shift/${scheduleId}`, { waitUntil: 'commit' })
      expect((await detail).status()).toBe(404)
      await expect(session.page.getByText(title, { exact: true })).toHaveCount(0)
      await expect(session.page.getByTestId('shift-transition-COLLECTING')).toHaveCount(0)
    }

    const session = await openAs(browser, admin); contexts.push(session)
    await session.page.goto(`${FE}/shift/${scheduleId}`, { waitUntil: 'commit' })
    await expect(session.page.getByText(title, { exact: true })).toBeVisible({ timeout: 60_000 })
    await expect(session.page.getByTestId('shift-transition-ARCHIVED')).toHaveCount(0)
    const button = session.page.getByTestId('shift-transition-COLLECTING')
    await expect(button).toBeVisible()
    const response = responseOf(session.page, new RegExp(`/api/v1/shifts/schedules/${scheduleId}/transition$`), 'POST')
    await button.click()
    expect((await response).status()).toBe(200)
    await expect.poll(state).toBe('COLLECTING')
    await expect(session.page.getByTestId('shift-transition-ADJUSTING')).toBeVisible()
    await session.page.reload()
    await expect(session.page.getByTestId('shift-transition-ADJUSTING')).toBeVisible({ timeout: 60_000 })
    // 公開済みの検体を作り、逆行と同状態への遷移をそれぞれ拒否する。
    await must(admin, 'POST', `${transition}ADJUSTING`)
    await must(admin, 'POST', `${transition}PUBLISHED`)
    expect(state()).toBe('PUBLISHED')
    for (const target of ['COLLECTING', 'PUBLISHED']) {
      const rejected = await apiAs(admin, 'POST', `${transition}${target}`)
      expect(rejected.status, `PUBLISHED → ${target}`).toBe(409)
      expect(rejected.body.error.code).toBe('SHIFT_012')
      expect(state()).toBe('PUBLISHED')
    }

    // 公開済みからの正規アーカイブは確認ダイアログを含め画面で操作する。
    await session.page.reload()
    const archive = session.page.getByTestId('shift-transition-ARCHIVED')
    await expect(archive).toBeVisible({ timeout: 60_000 })
    await expect(session.page.getByTestId('shift-transition-COLLECTING')).toHaveCount(0)
    await archive.click()
    const dialog = session.page.getByRole('alertdialog')
    await expect(dialog.getByText('シフト表をアーカイブしますか？')).toBeVisible()
    const archiveResponse = responseOf(session.page, new RegExp(`/api/v1/shifts/schedules/${scheduleId}/transition$`), 'POST')
    await dialog.getByRole('button', { name: 'アーカイブする' }).click()
    expect((await archiveResponse).status()).toBe(200)
    await expect.poll(state).toBe('ARCHIVED')
    await session.page.reload()
    await expect(session.page.getByText(title, { exact: true })).toBeVisible({ timeout: 60_000 })
    await expect(session.page.getByTestId('shift-transition-ARCHIVED')).toHaveCount(0)
    for (const { apiOrigins } of contexts) expect([...apiOrigins]).toEqual([new URL(API).origin])
  } finally {
    for (const { context } of contexts) await context.close()
    const failures: string[] = []
    if (scheduleId && admin) {
      const result = await apiAs(admin, 'DELETE', `/api/v1/shifts/schedules/${scheduleId}`)
      if (![200, 204, 404].includes(result.status)) failures.push(`schedule ${scheduleId}: ${result.status}`)
    }
    for (const asset of [...readAssets(ledger)].reverse()) {
      const result = await apiAs(asset.owner, 'DELETE', asset.path)
      if (![200, 204, 404].includes(result.status)) failures.push(`${asset.label}: ${result.status}`)
    }
    for (const actor of actors.reverse()) {
      const result = await apiAs(actor, 'DELETE', '/api/v1/users/me', { currentPassword: actor.password })
      if (result.status !== 200) failures.push(`user ${actor.id}: ${result.status}`)
    }
    if (!failures.length) rmSync(ledger, { force: true })
    expect(failures, '後始末失敗').toEqual([])
  }
})
