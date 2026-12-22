import { expect, test, type APIRequestContext, type Browser, type Page, type Response } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'
import {
  activePenalties,
  archiveAMarkedListings,
  changeRecruitmentFlag,
  cleanUpScope,
  confirmPendingFixtures,
  createSystemActor,
  noShowFacts,
  openFixtureDb,
  penaltyRows,
  prepareWaiverFixture,
  projectedWaiverMetadata,
  recruitmentFlag,
  resultNotice,
  scopePath,
  scopeTypes,
  waiverLinks,
  type WaiverFixture,
} from './helpers/c09-no-show-waiver-fixture'

/**
 * 実機では playwright-real.config.ts で同一統合 HEAD の BE 8085・FE 3005 と C09 専用 DB を使う。
 * 検証用スナップショットに frontend と backend/scripts の既存依存関係を導入し、公式シードを事前に実行する。
 * 試験では所有スコープを論理削除する。試験ユーザー・操作履歴など残る行は外側の実行手順で
 * C09 専用 Compose の DB とボリュームを破棄して片付ける。
 *
 * 別途確認する項目
 * - モバイル 390×844 でヘッダーのメニューから免除画面に入り、選択・試算・理由入力・確定のタッチ領域が 44px 以上か測る。
 * - ja/en/zh/ko/es/de ごとに別コンテキストでアカウントの言語を切り替え、一覧・試算・理由・結果・詳細を確認する。
 * - Gate OFF の補助検証では保存済みの原本だけを読み、finally で実フラグを元に戻す。
 */
test.use({ screenshot: 'off', trace: 'off', video: 'off' })
test.setTimeout(180_000)

type Operation = { operationId: string, selectedCount: number, outcome: string }
type Detail = Operation & {
  reason: string | null
  reasonErased: boolean
  selectedNoShows: { noShowRecordId: number }[]
  actualLift?: boolean
  penalties?: {
    penaltyId: number
    appliedScopeType: string
    triggerScopeId: number
    threshold: number
    countBefore: number
    countAfter: number
    lifted: boolean
  }[]
}

const fixtures = new Map<WaiverFixture['a']['type'], WaiverFixture>()
const ownedScopes: { scope: WaiverFixture['a'], admin: WaiverFixture['aAdmin'] }[] = []
let db: Awaited<ReturnType<typeof openFixtureDb>>
let api: APIRequestContext
let system: Awaited<ReturnType<typeof createSystemActor>>
let continuingFixture: WaiverFixture

test.beforeAll(async ({ playwright }) => {
  // 定期ジョブや直前の実行がバッチのロックを5分間保持する場合がある。
  test.setTimeout(480_000)
  db = await openFixtureDb()
  api = await playwright.request.newContext()
  system = await createSystemActor(db, api)
  expect((await recruitmentFlag(api, system)).isEnabled, '前提データ作成前に募集フラグを確認する').toBe(true)
  const register = (scope: WaiverFixture['a'], admin: WaiverFixture['aAdmin']) => {
    ownedScopes.push({ scope, admin })
  }
  for (const type of scopeTypes) {
    fixtures.set(type, await prepareWaiverFixture(db, api, type, system, register))
  }
  continuingFixture = await prepareWaiverFixture(db, api, 'TEAM', system, register, 2)
  await confirmPendingFixtures(api, system)
})

test.afterAll(async () => {
  const failures: unknown[] = []
  try {
    for (const { scope, admin } of ownedScopes) {
      try {
        await cleanUpScope(api, scope, admin)
      } catch (error) {
        failures.push(error)
      }
    }
  } finally {
    await Promise.all([api?.dispose(), db?.end()])
  }
  if (failures.length) throw new AggregateError(failures, 'C09 が作成したスコープの後片付け')
})

function watchApi(page: Page, method: string, path: string): Promise<Response> {
  return page.waitForResponse(response => {
    const url = new URL(response.url())
    return url.origin === process.env.API_BASE_URL && url.pathname === '/api/v1' + path
      && response.request().method() === method
  })
}

async function payload<T>(response: Response, status = 200): Promise<T> {
  expect(response.status(), response.request().method() + ' ' + new URL(response.url()).pathname).toBe(status)
  return ((await response.json()) as { data: T }).data
}

async function inBrowser<T>(
  browser: Browser,
  actor: Pick<WaiverFixture['target'], 'email' | 'password'>,
  use: (page: Page) => Promise<T>,
): Promise<T> {
  const context = await browser.newContext({
    baseURL: process.env.BASE_URL,
    viewport: { width: 1440, height: 900 },
    storageState: { cookies: [], origins: [] },
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
  })
  let result: T
  try {
    const page = await context.newPage()
    await loginViaApi(page, { email: actor.email, password: actor.password }, { deferNavigation: true })
    result = await use(page)
  } catch (error) {
    try {
      await context.close()
    } catch (cleanupError) {
      throw new AggregateError([error, cleanupError], 'C09のブラウザー操作と後片付けに失敗しました', { cause: error })
    }
    throw error
  }
  await context.close()
  return result
}

function numericScopePath(scope: WaiverFixture['a']): string {
  return '/scopes/' + scope.type + '/' + scope.numericId
}

function sorted(ids: number[]): number[] {
  return [...ids].sort((left, right) => left - right)
}

async function assertLiveDetail(
  page: Page,
  response: Response,
  operation: Operation,
  recordIds: number[],
  reason: string,
): Promise<Detail> {
  const detail = await payload<Detail>(response)
  expect(detail).toMatchObject({
    ...operation, reason, reasonErased: false,
  })
  expect(sorted(detail.selectedNoShows.map(item => item.noShowRecordId))).toEqual(recordIds)
  const renderedReason = page.getByText(reason, { exact: true })
  await expect(renderedReason).toBeVisible()
  await expect(renderedReason).toHaveText(reason)
  if (reason.length === 4096) {
    await expect.poll(async () => renderedReason.evaluate((element) => {
      element.scrollIntoView({ block: 'end', inline: 'nearest', behavior: 'instant' })
      const lastText = element.lastChild
      if (!lastText || lastText.nodeType !== Node.TEXT_NODE || !lastText.textContent) return false
      const end = document.createRange()
      end.setStart(lastText, lastText.textContent.length - 1)
      end.setEnd(lastText, lastText.textContent.length)
      const rect = end.getBoundingClientRect()
      const visibleElement = document.elementFromPoint(rect.left + rect.width / 2, rect.top + rect.height / 2)
      return rect.width > 0 && visibleElement !== null && element.contains(visibleElement)
    }), { message: 'スクロール後に末尾の文字が画面に収まる' }).toBe(true)
  }
  return detail
}

async function assertDirectDenial(
  page: Page, uiPath: string, apiPath: string, status: 403 | 404, reason: string,
): Promise<void> {
  const response = watchApi(page, 'GET', apiPath)
  await page.goto(uiPath)
  const denied = await response
  expect(denied.status()).toBe(status)
  expect(await denied.text()).not.toContain(reason)
  await expect(page.locator('main [role="alert"]')).toBeVisible()
  await expect(page.getByText(reason, { exact: true })).toHaveCount(0)
}

async function grantOrganizationWaiverInBrowser(browser: Browser, fixture: WaiverFixture): Promise<void> {
  const grant = fixture.orgGrant
  if (grant === null) throw new Error('組織の既存権限グループが準備されていません')
  const path = scopePath(fixture.a)
  const groupsPath = path + '/permission-groups'
  const originalName = '募集の欠席処分免除'
  const renamed = '募集の欠席処分免除担当'

  await inBrowser(browser, fixture.aAdmin, async (page) => {
    await page.goto(groupsPath)
    await waitForHydration(page)
    const initialSetup = page.getByTestId('member-permission-setup')
    await expect(initialSetup).toBeVisible()
    await initialSetup.getByRole('button', { name: 'あとで決める', exact: true }).click()
    await expect(initialSetup).toBeHidden()
    await expect(page.getByRole('main')).toBeVisible()
    await expect(page.getByTestId('group-edit-' + grant.existingGroupId)).toBeVisible()
    await page.getByTestId('permission-group-create').click()
    await page.getByTestId('pf-name').fill(originalName)
    await page.getByTestId('pf-target-role').click()
    await page.getByRole('option', { name: '副管理者', exact: true }).filter({ visible: true }).first().click()
    const permission = page.getByTestId('pf-perm-' + grant.waiverPermissionId)
    await expect(permission.locator('input[type="checkbox"]')).toBeEnabled()
    await permission.click()
    await expect(permission.locator('input[type="checkbox"]')).toBeChecked()

    const create = watchApi(page, 'POST', groupsPath)
    await page.getByTestId('pf-submit').click()
    const createdResponse = await create
    expect(createdResponse.request().postDataJSON()).toEqual({
      name: originalName, targetRole: 'DEPUTY_ADMIN', permissionIds: [grant.waiverPermissionId],
    })
    const created = await payload<{ id: number, permissions: string[] }>(createdResponse, 201)
    expect(created.permissions).toEqual(['MANAGE_RECRUITMENT_PENALTIES'])
    await expect(page.getByTestId('pf-saved')).toBeVisible()
    await page.getByRole('button', { name: '閉じる', exact: true }).last().click()

    await page.getByTestId('group-edit-' + created.id).click()
    await expect(page.getByTestId('pf-name')).toHaveValue(originalName)
    await expect(permission.locator('input[type="checkbox"]')).toBeChecked()
    await page.getByTestId('pf-name').fill(renamed)

    const update = watchApi(page, 'PATCH', groupsPath + '/' + created.id)
    await page.getByTestId('pf-submit').click()
    const updatedResponse = await update
    expect(updatedResponse.request().postDataJSON()).toEqual({
      name: renamed, targetRole: 'DEPUTY_ADMIN', permissionIds: [grant.waiverPermissionId],
    })
    expect(await payload(updatedResponse)).toMatchObject({
      id: created.id, name: renamed, targetRole: 'DEPUTY_ADMIN', permissions: ['MANAGE_RECRUITMENT_PENALTIES'],
    })
    await expect(page.getByTestId('pf-saved')).toBeVisible()
    await page.getByTestId('pf-go-members').click()
    await expect(page).toHaveURL(process.env.BASE_URL + path + '/members')

    const manage = page.getByTestId('member-permission-groups-' + fixture.deputy.userId)
    await manage.click()
    const existing = page.getByTestId('pg-check-' + grant.existingGroupId).locator('input[type="checkbox"]')
    const newGroup = page.getByTestId('pg-check-' + created.id)
    const added = newGroup.locator('input[type="checkbox"]')
    await expect(existing).toBeChecked()
    await expect(added).not.toBeChecked()
    await newGroup.click()
    await expect(added).toBeChecked()
    await expect(page.getByTestId('pg-diff-add')).toContainText(renamed)
    await expect(page.getByTestId('pg-diff-remove')).toHaveCount(0)

    const assign = watchApi(page, 'PUT', path + '/members/' + fixture.deputy.userId + '/permission-groups')
    await page.getByTestId('pg-assign-submit').click()
    const assigned = await assign
    expect(assigned.status()).toBe(200)
    expect(assigned.request().postDataJSON()).toEqual({ groupIds: sorted([grant.existingGroupId, created.id]) })
    await expect(page.getByTestId('pg-assign-submit')).toBeHidden()

    await page.reload()
    await manage.click()
    await expect(existing).toBeChecked()
    await expect(added).toBeChecked()
  })
}

async function waiveInBrowser(
  browser: Browser,
  fixture: WaiverFixture,
  selectedIds: number[],
  reason: string,
  outcome: 'LIFTED' | 'CONTINUES',
): Promise<Operation> {
  const a = numericScopePath(fixture.a)
  const inputPath = a + '/no-show-waivers'
  const anchorsPath = a + '/no-show-waiver-anchors'
  const aRecordIds = sorted(fixture.aMarks.map(mark => mark.id))
  const previewMessage = outcome === 'LIFTED'
    ? '選択した記録を免除すると、ペナルティは解除される見込みです。'
    : '選択した記録を免除しても、ペナルティは継続する見込みです。'
  const resultMessage = outcome === 'LIFTED'
    ? '選択した欠席記録を免除し、ペナルティを解除しました。'
    : '選択した欠席記録を免除しました。ペナルティは継続します。'

  return await inBrowser(browser, fixture.deputy, async (page) => {
    await page.goto(scopePath(fixture.a))
    await waitForHydration(page)
    await expect(page.getByRole('main')).toBeVisible()
    const entry = page.getByRole('link', { name: '欠席記録の免除', exact: true })
    await expect(entry).toHaveAttribute('href', inputPath)
    const initialRequest = watchApi(page, 'GET', anchorsPath)
    await entry.click()
    await expect(page).toHaveURL(process.env.BASE_URL + inputPath)
    const anchors = await payload<{ anchorRecordId: number, targetDisplayName: string }[]>(await initialRequest)
    expect(sorted(anchors.map(item => item.anchorRecordId))).toEqual(aRecordIds)
    expect(anchors.map(item => item.targetDisplayName)).toEqual([fixture.target.name, fixture.target.name])
    const anchor = a + '/no-shows/' + anchors[0]!.anchorRecordId + '/waivers'
    const anchorButtons = page.getByRole('button', { name: new RegExp(fixture.target.name) })
    await expect(anchorButtons).toHaveCount(anchors.length)

    const candidatesRequest = watchApi(page, 'GET', anchor + '/candidates')
    await anchorButtons.first().click()
    const candidates = await payload<{ noShowRecordId: number, recordedAt: string }[]>(await candidatesRequest)
    expect(sorted(candidates.map(item => item.noShowRecordId))).toEqual(aRecordIds)
    for (const item of candidates) {
      expect(Object.keys(item).sort()).toEqual(['noShowRecordId', 'recordedAt'])
      const id = item.noShowRecordId
      if (selectedIds.includes(id)) {
        await page.locator('label[for="absence-' + id + '"]').click()
        await expect(page.locator('#absence-' + id)).toBeChecked()
      } else {
        await expect(page.locator('#absence-' + id)).not.toBeChecked()
      }
    }
    await expect(page.locator('#absence-' + fixture.bMark.id)).toHaveCount(0)
    await expect(page.getByText(selectedIds.length + '件を選択', { exact: true })).toBeVisible()

    const previewRequest = watchApi(page, 'POST', anchor + '/preview')
    await page.getByRole('button', { name: '結果を確認', exact: true }).click()
    const previewResponse = await previewRequest
    const selection = previewResponse.request().postDataJSON() as { selectedNoShowIds: number[] }
    expect(sorted(selection.selectedNoShowIds)).toEqual(selectedIds)
    const preview = await payload<{ selectedCount: number, outcome: string, previewFingerprint: string }>(previewResponse)
    expect(Object.keys(preview).sort()).toEqual(['outcome', 'previewFingerprint', 'selectedCount'])
    expect(preview).toMatchObject({ selectedCount: selectedIds.length, outcome })
    await expect(page.getByRole('status').filter({ hasText: previewMessage })).toBeVisible()

    const textarea = page.getByLabel('免除理由', { exact: true })
    const confirm = page.getByRole('button', { name: '選択した記録を免除', exact: true })
    await expect(confirm).toBeDisabled()
    await textarea.fill('あ'.repeat(149))
    await expect(confirm).toBeDisabled()
    await textarea.fill('あ'.repeat(4096))
    await expect(confirm).toBeEnabled()
    await textarea.fill('あ'.repeat(4097))
    await expect(confirm).toBeDisabled()
    await textarea.fill(reason)
    await expect(confirm).toBeEnabled()
    const confirmRequest = watchApi(page, 'POST', anchor)
    await confirm.click()
    const confirmResponse = await confirmRequest
    const confirmedSelection = confirmResponse.request().postDataJSON() as {
      selectedNoShowIds: number[], previewFingerprint: string, reason: string
    }
    expect(sorted(confirmedSelection.selectedNoShowIds)).toEqual(selectedIds)
    expect(confirmedSelection.previewFingerprint).toBe(preview.previewFingerprint)
    expect(confirmedSelection.reason).toBe(reason)
    expect(Array.from(confirmedSelection.reason)).toHaveLength(reason.length)
    const result = await payload<Operation>(confirmResponse)
    expect(Object.keys(result).sort()).toEqual(['operationId', 'outcome', 'selectedCount'])
    expect(result).toMatchObject({ selectedCount: selectedIds.length, outcome })
    expect(result.operationId).toMatch(/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/)
    await expect(page.getByRole('status').filter({ hasText: resultMessage })).toBeVisible()
    const auditPath = a + '/waiver-audit/' + result.operationId
    const audit = page.locator('a[href="' + auditPath + '"]')
    await expect(audit).toBeVisible()
    const detail = watchApi(page, 'GET', a + '/audit-logs/recruitment-waivers/' + result.operationId)
    await audit.click()
    await expect(page).toHaveURL(process.env.BASE_URL + auditPath)
    await assertLiveDetail(page, await detail, result, selectedIds, reason)
    return result
  })
}

for (const type of scopeTypes) {
  const listingMode = type === 'TEAM' ? 'アーカイブ済み募集のみ' : 'ライブ募集'
  test(type + ' ' + listingMode + 'のAで補佐が2件を免除し、B起因のGLOBAL制限を解除する', async ({ browser }, testInfo) => {
    const fixture = fixtures.get(type)!
    const a = numericScopePath(fixture.a)
    const b = numericScopePath(fixture.b)
    const inputPath = a + '/no-show-waivers'
    const anchorsPath = a + '/no-show-waiver-anchors'
    const aRecordIds = sorted(fixture.aMarks.map(mark => mark.id))
    const reasonLength = type === 'TEAM' ? 150 : 4096
    const endOfReason = '【以上】'
    const reason = '参加状況と経緯を確認したため、選んだ記録を免除します。'
      .repeat(reasonLength).slice(0, reasonLength - endOfReason.length) + endOfReason

    const facts = await noShowFacts(db, fixture)
    expect(facts).toHaveLength(3)
    expect(sorted(facts.filter(row => row.scopeId === fixture.a.numericId).map(row => row.id))).toEqual(aRecordIds)
    expect(facts.filter(row => row.scopeId === fixture.b.numericId).map(row => row.id)).toEqual([fixture.bMark.id])
    expect(facts.every(row => row.confirmed === 1 && row.reason === 'ADMIN_MARKED'
      && row.disputed === 0 && row.disputeResolution === null)).toBe(true)

    const penalties = await penaltyRows(db, fixture)
    expect(penalties).toEqual([expect.objectContaining({
      scopeType: 'GLOBAL', scopeId: null, settingId: fixture.bSettingId, recordedCount: 3, lifted: 0, liftReason: null,
    })])
    const [before] = penalties
    const activeBefore = await activePenalties(api, fixture.target)
    expect(activeBefore).toEqual([expect.objectContaining({ id: before!.id, scopeType: 'GLOBAL' })])

    if (type === 'TEAM') {
      await test.step('Aの対象募集だけを論理削除しても欠席事実とGLOBAL制限が残る', async () => {
        await archiveAMarkedListings(db, api, fixture)
        expect(await noShowFacts(db, fixture)).toEqual(facts)
        expect(await penaltyRows(db, fixture)).toEqual(penalties)
        expect(await activePenalties(api, fixture.target)).toEqual(activeBefore)
      })
    }

    if (type === 'ORGANIZATION') {
      await test.step('組織ADMINが免除グループを作成・改名し、既存割当を保って補佐に追加する', async () => {
        await grantOrganizationWaiverInBrowser(browser, fixture)
      })
    }

    if (type === 'TEAM') {
      await test.step('モバイルの管理画面から免除へのリンクに十分な操作領域がある', async () => {
        await inBrowser(browser, fixture.deputy, async (page) => {
          for (const viewport of [{ width: 390, height: 844 }, { width: 360, height: 800 }]) {
            await page.setViewportSize(viewport)
            for (const screen of ['no-shows', 'penalty-settings']) {
              await page.goto(a + '/' + screen)
              await waitForHydration(page)
              const link = page.locator('a[href="' + inputPath + '"]')
              await expect(link).toBeVisible()
              const rect = await link.boundingBox()
              expect(rect).not.toBeNull()
              expect(rect!.width).toBeGreaterThanOrEqual(44)
              expect(rect!.height).toBeGreaterThanOrEqual(44)
            }
          }
        })
      })
    }

    const operation = await test.step('通常ヘッダーから実際に選択・試算・理由入力・確定する', () =>
      waiveInBrowser(browser, fixture, aRecordIds, reason, 'LIFTED'),
    )

    expect(await noShowFacts(db, fixture)).toEqual(facts)
    expect(await waiverLinks(db, operation.operationId)).toEqual(aRecordIds)
    expect(await penaltyRows(db, fixture)).toEqual([{ ...before!, lifted: 1, liftReason: 'NO_SHOW_WAIVER' }])
    expect(await activePenalties(api, fixture.target)).toEqual([])

    const targetPath = '/notifications/recruitment-waivers/' + operation.operationId
    const scopeAuditPath = a + '/waiver-audit/' + operation.operationId
    const scopeDetail = a + '/audit-logs/recruitment-waivers/' + operation.operationId
    const systemAuditPath = '/system-admin/waiver-audit/' + operation.operationId
    const systemDetail = '/admin/audit-logs/recruitment-waivers/' + operation.operationId

    await test.step('本人通知の1件をクリックして選択2件と理由全文を確認する', async () => {
      await expect.poll(async () => (await resultNotice(db, fixture, targetPath)).length).toBe(1)
      const [notice] = await resultNotice(db, fixture, targetPath)
      expect(notice!.body).not.toContain(reason)
      await inBrowser(browser, fixture.target, async (page) => {
        await page.goto('/notifications')
        const row = page.locator('[data-notification-id="' + notice!.id + '"]')
        await expect(row).toContainText('募集ペナルティは解除されました。')
        const detail = watchApi(page, 'GET', targetPath)
        await row.click()
        await expect(page).toHaveURL(process.env.BASE_URL + targetPath)
        expect((await assertLiveDetail(page, await detail, operation, aRecordIds, reason)).penalties).toBeUndefined()
        await assertDirectDenial(page, inputPath, anchorsPath, 403, reason)
        await assertDirectDenial(page, scopeAuditPath, scopeDetail, 404, reason)
      })
    })

    await test.step('A監査一覧とSYSTEM監査一覧のリンクから各原本を開く', async () => {
      // 一覧は入場時に取得するため、中央監査への非同期反映を待つ。
      await expect.poll(
        () => projectedWaiverMetadata(db, fixture, operation.operationId),
        { message: '中央監査に安全なメタデータの操作行が1件反映される' },
      ).toEqual([{
        operationId: operation.operationId,
        selectedCount: operation.selectedCount,
        outcome: operation.outcome,
      }])
      await inBrowser(browser, fixture.aAdmin, async (page) => {
        await page.goto(scopePath(fixture.a) + '/audit-logs')
        const detail = watchApi(page, 'GET', scopeDetail)
        await page.locator('a[href="' + scopeAuditPath + '"]').click()
        await expect(page).toHaveURL(process.env.BASE_URL + scopeAuditPath)
        expect((await assertLiveDetail(page, await detail, operation, aRecordIds, reason)).penalties).toBeUndefined()
      })
      await inBrowser(browser, system, async (page) => {
        await page.goto('/admin/audit-logs')
        const detail = watchApi(page, 'GET', systemDetail)
        await page.locator('a[href="' + systemAuditPath + '"]').click()
        await expect(page).toHaveURL(process.env.BASE_URL + systemAuditPath)
        expect((await assertLiveDetail(page, await detail, operation, aRecordIds, reason)).penalties)
          .toEqual([expect.objectContaining({
            appliedScopeType: 'GLOBAL', triggerScopeId: fixture.b.numericId, countBefore: 3, countAfter: 1,
          })])
      })
    })

    await test.step('別tenantのADMINもAの管理と本人原本の直URLを読めない', async () => {
      await inBrowser(browser, fixture.bAdmin, async (page) => {
        await assertDirectDenial(page, inputPath, anchorsPath, 403, reason)
        await assertDirectDenial(page, b + '/waiver-audit/' + operation.operationId,
          b + '/audit-logs/recruitment-waivers/' + operation.operationId, 404, reason)
        await assertDirectDenial(page, targetPath, targetPath, 404, reason)
      })
    })

    if (type === 'ORGANIZATION') {
      await test.step('補助検証 Gate OFFでも本人の既存原本を開ける', async () => {
        const flag = await recruitmentFlag(api, system)
        expect(flag.isEnabled).toBe(true)
        try {
          await changeRecruitmentFlag(api, system, flag, false)
          await inBrowser(browser, fixture.target, async (page) => {
            const detail = watchApi(page, 'GET', targetPath)
            await page.goto(targetPath)
            await assertLiveDetail(page, await detail, operation, aRecordIds, reason)
          })
        } finally {
          await changeRecruitmentFlag(api, system, flag, flag.isEnabled)
        }
      })
    }

    await testInfo.attach('c09-owned-facts-and-recalculation', {
      contentType: 'application/json',
      body: JSON.stringify({
        scopeType: type, operationId: operation.operationId,
        ...(type === 'TEAM' ? { archivedAListingsBeforeWaiver: 2 } : {}),
        noShowFactsBefore: { a: 2, b: 1 }, noShowFactsAfter: { a: 2, b: 1 },
        linkedA: aRecordIds.length, linkedB: 0, globalBefore: 'ACTIVE', globalAfter: 'NO_SHOW_WAIVER',
      }),
    })
  })
}

test('TEAMでAの1件だけを免除しても、閾値2に達しているB起因のGLOBAL制限は継続する', async ({ browser }, testInfo) => {
  const fixture = continuingFixture
  const aRecordIds = sorted(fixture.aMarks.map(mark => mark.id))
  const selectedIds = [aRecordIds[0]!]
  const reason = '参加状況を確認し、該当する欠席記録だけを免除します。'.repeat(150).slice(0, 150)
  const facts = await noShowFacts(db, fixture)
  expect(facts.map(row => row.id)).toEqual(sorted([...aRecordIds, fixture.bMark.id]))
  expect(facts.filter(row => row.scopeType === 'TEAM' && row.scopeId === fixture.a.numericId).map(row => row.id))
    .toEqual(aRecordIds)
  expect(facts.filter(row => row.scopeType === 'TEAM' && row.scopeId === fixture.b.numericId).map(row => row.id))
    .toEqual([fixture.bMark.id])
  expect(facts.every(row => row.confirmed === 1 && row.reason === 'ADMIN_MARKED'
    && row.disputed === 0 && row.disputeResolution === null)).toBe(true)

  const penalties = await penaltyRows(db, fixture)
  expect(penalties).toEqual([expect.objectContaining({
    scopeType: 'GLOBAL', scopeId: null, settingId: fixture.bSettingId, recordedCount: 3, lifted: 0, liftReason: null,
  })])
  const [before] = penalties
  const activeBefore = await activePenalties(api, fixture.target)
  expect(activeBefore).toEqual([expect.objectContaining({ id: before!.id, scopeType: 'GLOBAL' })])

  const operation = await test.step('通常ヘッダーから1件を選び、継続見込みを確認して理由付きで免除する', () =>
    waiveInBrowser(browser, fixture, selectedIds, reason, 'CONTINUES'),
  )

  expect(await noShowFacts(db, fixture)).toEqual(facts)
  const links = await waiverLinks(db, operation.operationId)
  expect(links).toEqual(selectedIds)
  expect(await penaltyRows(db, fixture)).toEqual(penalties)
  expect(await activePenalties(api, fixture.target)).toEqual(activeBefore)

  const evidence = await test.step('SYSTEM原本で同じ処分の再計算3→2、閾値2、解除なしを確認する', () =>
    inBrowser(browser, system, async (page) => {
      const response = watchApi(page, 'GET', '/admin/audit-logs/recruitment-waivers/' + operation.operationId)
      await page.goto('/system-admin/waiver-audit/' + operation.operationId)
      const detail = await assertLiveDetail(page, await response, operation, selectedIds, reason)
      expect(detail.actualLift).toBe(false)
      expect(detail.penalties).toEqual([expect.objectContaining({
        penaltyId: before!.id, appliedScopeType: 'GLOBAL', triggerScopeId: fixture.b.numericId,
        threshold: 2, countBefore: 3, countAfter: 2, lifted: false,
      })])
      await expect(page.getByText(/3 → 2/)).toBeVisible()
      return detail.penalties
    }),
  )
  await testInfo.attach('c09-continuing-global-penalty', {
    contentType: 'application/json',
    body: JSON.stringify({
      operationId: operation.operationId, outcome: operation.outcome, linkedNoShowIds: links,
      noShowFactsBefore: facts.map(row => row.id), noShowFactsAfter: (await noShowFacts(db, fixture)).map(row => row.id),
      globalPenaltyId: before!.id, evidence,
    }),
  })
})
