import path from 'node:path'
import { mkdirSync, rmSync, writeFileSync } from 'node:fs'
import { test } from '@playwright/test'
import { API, FE, RUN, apiAs, createActor, createTeam, expect, joinAsMember, must, openAs, readAssets, refreshActorToken, responseOf, sql, type Actor } from './helpers/n1p1-world'

// API は認証・合成前提作成・後始末だけ。本人履歴の取得・表示は /my の入口から画面で確認する。
test.use({ storageState: { cookies: [], origins: [] } })
test.setTimeout(420_000)

test('本人希望と交代履歴を公開取消後も本人画面に保持する', async ({ browser }) => {
  for (const key of ['BASE_URL', 'API_BASE_URL', 'N1P1_MYSQL_CONTAINER', 'N1P1_MYSQL_DATABASE', 'N1P1_VALKEY_CONTAINER', 'CMP0653_REAL_DB']) expect(process.env[key], key).toBeTruthy()
  expect(process.env.CMP0653_REAL_DB).toBe(process.env.N1P1_MYSQL_DATABASE)
  expect(process.env.N1P1_MYSQL_DATABASE).toBe('cmp0653_real_261230')
  expect(process.env.N1P1_MYSQL_CONTAINER).toBe('cmp0653-real-261230-mysql')
  expect(process.env.N1P1_VALKEY_CONTAINER).toBe('cmp0653-real-261230-valkey')
  expect(API).toBe('http://localhost:18083')
  expect(FE).toBe('http://localhost:13083')
  const ledger = path.resolve('tests/e2e/.auth', `cmp0653-${RUN}.json`)
  const out = path.resolve(process.env.CMP0653_EVIDENCE_DIR || 'test-results/cmp0653-real')
  mkdirSync(out, { recursive: true })
  const actors: Actor[] = []
  const sessions: Awaited<ReturnType<typeof openAs>>[] = []
  const schedules: number[] = []
  let admin: Actor | undefined
  let operator: Actor | undefined
  let operatorRoleRowId = 0
  let scopeFlagOriginal: boolean | undefined
  let positionId = 0
  const observations: Array<Record<string, unknown>> = []
  try {
    // 専用DBの既定閉鎖を記録し、運営専用の合成利用者が正規管理APIで開放する。
    const flags = await must(null, 'GET', '/api/v1/public/feature-flags')
    scopeFlagOriginal = flags.data.find((f: { flagKey: string }) => f.flagKey === 'FEATURE_EXTENDED_SCOPE_ENABLED')?.enabled
    expect(typeof scopeFlagOriginal).toBe('boolean')
    operator = await createActor('c0653operator'); actors.push(operator)
    expect(sql(`SELECT COUNT(*) FROM user_roles WHERE user_id=${operator.id};`)).toBe('0')
    sql(`INSERT INTO user_roles (user_id, role_id, created_at, updated_at) VALUES (${operator.id}, 1, NOW(), NOW());`)
    operatorRoleRowId = Number(sql(`SELECT id FROM user_roles WHERE user_id=${operator.id} AND role_id=1 AND team_id IS NULL AND organization_id IS NULL;`))
    expect(Number.isSafeInteger(operatorRoleRowId) && operatorRoleRowId > 0).toBe(true)
    await refreshActorToken(operator)
    const opened = await must(operator, 'PUT', '/api/v1/system-admin/feature-flags/FEATURE_EXTENDED_SCOPE_ENABLED', { isEnabled: true })
    expect(opened.data.isEnabled).toBe(true)
    observations.push({ label: 'dedicated-feature-profile', original: scopeFlagOriginal, during: true, operatorId: operator.id, configurationApi: '/api/v1/system-admin/feature-flags/FEATURE_EXTENDED_SCOPE_ENABLED' })
    admin = await createActor('c0653admin'); actors.push(admin)
    const member = await createActor('c0653member'); actors.push(member)
    const peer = await createActor('c0653peer'); actors.push(peer)
    const outsider = await createActor('c0653other'); actors.push(outsider)
    const team = await createTeam(admin, `履歴0653${RUN}`, 'PUBLIC', ledger)
    await createTeam(outsider, `別チーム0653${RUN}`, 'PUBLIC', ledger)
    await joinAsMember('teams', admin, team.slug, member)
    await joinAsMember('teams', admin, team.slug, peer)
    const now = new Date()
    const day = new Date(now.getTime() + 7 * 86400000).toISOString().slice(0, 10)
    const position = await must(admin, 'POST', `/api/v1/shifts/positions?teamId=${team.numericId}`, { name: `担当${RUN}`, displayOrder: 1 })
    positionId = position.data.id
    const schedule = await must(admin, 'POST', `/api/v1/shifts/schedules?teamId=${team.numericId}`, { title: `本人履歴${RUN}`, startDate: day, endDate: day })
    const scheduleId: number = schedule.data.id; schedules.push(scheduleId)
    const draft = await must(admin, 'POST', `/api/v1/shifts/schedules?teamId=${team.numericId}`, { title: `非公開親${RUN}`, startDate: day, endDate: day })
    const draftId: number = draft.data.id; schedules.push(draftId)
    const slot = await must(admin, 'POST', `/api/v1/shifts/schedules/${scheduleId}/slots`, { slotDate: day, startTime: '09:00:00', endTime: '12:00:00', positionId, requiredCount: 2 })
    const slotId: number = slot.data.id
    const transition = `/api/v1/shifts/schedules/${scheduleId}/transition?status=`
    await must(admin, 'POST', transition + 'COLLECTING')
    const note = `本人希望だけのメモ${RUN}`
    const request = await must(member, 'POST', '/api/v1/shifts/requests', { scheduleId, slotId, slotDate: day, preference: 'PREFERRED', note })
    const requestId: number = request.data.id
    await must(admin, 'POST', transition + 'ADJUSTING')
    const slots = await must(admin, 'GET', `/api/v1/shifts/schedules/${scheduleId}/slots`)
    const currentSlot = slots.data.find((s: { id: number }) => s.id === slotId)
    expect(currentSlot).toBeTruthy()
    await must(admin, 'PATCH', `/api/v1/shifts/slots/${slotId}/assignments`, { addUserIds: [member.id, peer.id], removeUserIds: [], slotVersion: currentSlot.version })
    await must(admin, 'POST', transition + 'PUBLISHED')
    const reason = `本人交代だけの理由${RUN}`
    const swap = await must(member, 'POST', '/api/v1/shifts/swap-requests', { slotId, reason, targetUserIds: [peer.id] })
    const swapId: number = swap.data.id
    const own = await openAs(browser, member); sessions.push(own)
    async function openHistory(label: string) {
      await own.page.goto(`${FE}/my`, { waitUntil: 'commit' })
      const requestsResponse = responseOf(own.page, /\/api\/v1\/shifts\/my\/requests$/)
      const swapsResponse = responseOf(own.page, /\/api\/v1\/shifts\/my\/swap-requests$/)
      await own.page.locator('a[href="/my/shifts"]').click()
      expect((await requestsResponse).status()).toBe(200)
      expect((await swapsResponse).status()).toBe(200)
      await expect(own.page.getByTestId(`my-shift-request-${requestId}`)).toContainText(note)
      await expect(own.page.getByTestId(`my-swap-request-${swapId}`)).toContainText(reason)
      await expect(own.page.getByTestId('my-swaps').locator('a')).toHaveCount(0)
      await own.page.screenshot({ path: path.join(out, `${label}.png`), fullPage: true })
      observations.push({ label, url: own.page.url(), requestId, swapId, requestStatus: 200, swapStatus: 200 })
    }
    await openHistory('published-history')
    // 公開取消は合法な既存APIで前提を変更し、対象の履歴表示は再び画面から行う。
    await must(admin, 'POST', transition + 'ADJUSTING')
    expect(sql(`SELECT status FROM shift_schedules WHERE id=${scheduleId};`)).toBe('ADJUSTING')
    await openHistory('unpublished-history')
    const hiddenSlots = responseOf(own.page, new RegExp(`/api/v1/shifts/schedules/${scheduleId}/slots$`))
    await own.page.goto(`${FE}/shift/${scheduleId}`, { waitUntil: 'commit' })
    const slotsResponse = await hiddenSlots
    expect(slotsResponse.status()).toBe(200)
    const hiddenBody = await slotsResponse.json()
    expect(hiddenBody.data).toHaveLength(1)
    expect(hiddenBody.data[0].assignmentMasked).toBe(true)
    expect(hiddenBody.data[0].assignedUserIds).toEqual([])
    await expect(own.page.getByText('割当は非公開', { exact: true })).toBeVisible()
    await own.page.screenshot({ path: path.join(out, 'unpublished-assignment-masked.png'), fullPage: true })
    observations.push({ label: 'unpublished-assignment-masked', url: own.page.url(), responseStatus: 200, assignmentMasked: true, assignedUserIds: [] })
    for (const [actor, label] of [[peer, 'peer-empty'], [outsider, 'other-tenant-empty']] as const) {
      const session = await openAs(browser, actor); sessions.push(session)
      await session.page.goto(`${FE}/my`, { waitUntil: 'commit' })
      const req = responseOf(session.page, /\/api\/v1\/shifts\/my\/requests$/)
      const sw = responseOf(session.page, /\/api\/v1\/shifts\/my\/swap-requests$/)
      await session.page.locator('a[href="/my/shifts"]').click()
      expect((await req).status()).toBe(200); expect((await sw).status()).toBe(200)
      await expect(session.page.locator('[data-testid^="my-shift-request-"]')).toHaveCount(0)
      await expect(session.page.locator('[data-testid^="my-swap-request-"]')).toHaveCount(0)
      await expect(session.page.getByTestId('my-requests')).toBeVisible()
      await expect(session.page.getByTestId('my-swaps')).toBeVisible()
      await session.page.screenshot({ path: path.join(out, `${label}.png`), fullPage: true })
      observations.push({ label, url: session.page.url(), text: await session.page.getByTestId('my-requests').innerText(), swapsText: await session.page.getByTestId('my-swaps').innerText() })
    }
    const denial = responseOf(own.page, new RegExp(`/api/v1/shifts/schedules/${draftId}$`))
    await own.page.goto(`${FE}/shift/${draftId}`, { waitUntil: 'commit' })
    expect((await denial).status()).toBe(404)
    await expect(own.page.getByTestId('shift-load-error')).toBeVisible()
    await expect(own.page.getByText(`非公開親${RUN}`, { exact: true })).toHaveCount(0)
    await own.page.screenshot({ path: path.join(out, 'draft-parent-denied.png'), fullPage: true })
    observations.push({ label: 'draft-parent-denied', url: own.page.url(), responseStatus: 404, text: await own.page.locator('main').innerText() })
    for (const { apiOrigins } of sessions) expect([...apiOrigins]).toEqual([new URL(API).origin])
    writeFileSync(path.join(out, 'observations.json'), JSON.stringify(observations, null, 2))
  } finally {
    writeFileSync(path.join(out, 'observations.json'), JSON.stringify(observations, null, 2))
    for (const { context } of sessions) await context.close()
    const failures: string[] = []
    if (admin) {
      for (const id of schedules.reverse()) {
        const r = await apiAs(admin, 'DELETE', `/api/v1/shifts/schedules/${id}`)
        if (![200, 204, 404].includes(r.status)) failures.push(`schedule:${id}:${r.status}`)
      }
      if (positionId) {
        const r = await apiAs(admin, 'DELETE', `/api/v1/shifts/positions/${positionId}`)
        if (![200, 204, 404].includes(r.status)) failures.push(`position:${positionId}:${r.status}`)
      }
    }
    for (const asset of readAssets(ledger).reverse()) {
      const r = await apiAs(asset.owner, 'DELETE', asset.path)
      if (![200, 204, 404].includes(r.status)) failures.push(`asset:${r.status}`)
    }
    let scopeFlagRestored = false
    if (operator && scopeFlagOriginal !== undefined && operatorRoleRowId) {
      const r = await apiAs(operator, 'PUT', '/api/v1/system-admin/feature-flags/FEATURE_EXTENDED_SCOPE_ENABLED', { isEnabled: scopeFlagOriginal })
      scopeFlagRestored = r.status === 200 && r.body.data?.isEnabled === scopeFlagOriginal
      if (!scopeFlagRestored) failures.push(`flag-restore:${r.status}`)
      const affected = sql(`DELETE FROM user_roles WHERE id=${operatorRoleRowId} AND user_id=${operator.id} AND role_id=1 AND team_id IS NULL AND organization_id IS NULL; SELECT ROW_COUNT();`)
      if (affected !== '1') failures.push('operator-role-cleanup')
    }
    for (const actor of actors.reverse()) {
      const r = await apiAs(actor, 'DELETE', '/api/v1/users/me', { currentPassword: actor.password })
      if (r.status !== 200) failures.push(`user:${actor.id}:${r.status}`)
    }
    writeFileSync(path.join(out, 'cleanup.json'), JSON.stringify({ contextsClosed: sessions.length, scopeFlagOriginal, scopeFlagRestored, failures }, null, 2))
    if (!failures.length) rmSync(ledger, { force: true })
    expect(failures, '所有合成データの後始末').toEqual([])
  }
})
