import { expect, test, type Page } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'
import {
  ACCOUNTS, API_BASE, ORG_SCOPE, TEAM_SCOPE, addOrgMember, api, createCirculation,
  dataOf, dismissPermissionSetupDialogIfShown, getStatus, openSession, removeOrgMemberIfAdded,
  type Scope, type Session,
} from '../helpers/circulation-real'

// 各セッションは API でログインするため、既定の保存済み認証状態には依存しない。
test.use({ storageState: { cookies: [], origins: [] } })

/** 対象操作は画面から行う。完了文書を作るため専用 DB でのみ実行する。 */
const enabled = process.env.CMP_0229_DEDICATED_DB === '1'
const runTag = `CMP0229-${Date.now().toString(36)}`
const targets: Array<{ label: string, scope: Scope, admin: string, member: string }> = [
  { label: 'team', scope: TEAM_SCOPE, admin: ACCOUNTS.teamAdmin, member: ACCOUNTS.teamMemberOrgAdmin },
  { label: 'organization', scope: ORG_SCOPE, admin: ACCOUNTS.teamMemberOrgAdmin, member: ACCOUNTS.orgMember },
]

function assertLocal(url: string) {
  const host = new URL(url).hostname
  if (host !== 'localhost' && host !== '127.0.0.1' && host !== '[::1]') throw new Error(`専用ローカル環境以外は実行できません: ${host}`)
}

async function openFromScope(page: Page, scope: Scope) {
  const listPath = `/${scope.kind}/${scope.slug}/circulation`
  await page.goto(`/${scope.kind}/${scope.slug}`, { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  await dismissPermissionSetupDialogIfShown(page)
  await page.getByRole('button', { name: /^やること・確認/ }).click()
  const link = page.locator(`a[href="${listPath}"]`).first()
  await expect(link).toBeVisible({ timeout: 30_000 })
  await link.click()
  await expect(page).toHaveURL(new RegExp(`${listPath}$`))
  await expect(page.getByRole('heading', { name: '回覧板', exact: true })).toBeVisible()
}

async function openListDirect(page: Page, scope: Scope) {
  await page.goto(`/${scope.kind}/${scope.slug}/circulation`, { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  await dismissPermissionSetupDialogIfShown(page)
  await expect(page.getByRole('heading', { name: '回覧板', exact: true })).toBeVisible()
}

async function openDetail(page: Page, title: string) {
  await page.getByRole('button').filter({ has: page.getByRole('heading', { name: title, exact: true }) }).click()
  const dialog = page.getByRole('dialog').filter({ hasText: title })
  await expect(dialog).toBeVisible()
  return dialog
}

for (const target of targets) {
  // 導線欠落を独立して記録し、機能の URL 直打ち確認や別スコープの試験を止めない。
  test(`${target.label} の通常入口から回覧一覧へ進める`, async ({ browser, baseURL }) => {
    test.skip(!enabled, '専用 seed DB で CMP_0229_DEDICATED_DB=1 を指定して実行する')
    assertLocal(API_BASE)
    assertLocal(baseURL ?? '')
    const session = await openSession(browser, target.admin)
    try { await openFromScope(session.page, target.scope) }
    finally { await session.ctx.close() }
  })

  test.describe.serial(`CMP-260930-0229 ${target.label} 回覧スキップ実機`, () => {
    test.skip(!enabled, '専用 seed DB で CMP_0229_DEDICATED_DB=1 を指定して実行する')
    test.setTimeout(120_000)
    let admin: Session
    let member: Session
    let membership: { added: boolean, inviteId?: number } = { added: false }
    const created: number[] = []
    const selfTitle = `${runTag}-${target.label}-self`
    const adminTitle = `${runTag}-${target.label}-admin`
    let selfId: number
    let adminId: number
    let createdSealId: number | undefined
    let sealLabel: string

    test.beforeAll(async ({ browser, baseURL }) => {
      assertLocal(API_BASE)
      assertLocal(baseURL ?? '')
      admin = await openSession(browser, target.admin)
      member = await openSession(browser, target.member)
      if (target.scope === ORG_SCOPE) membership = await addOrgMember(admin, member)
      const seals = await api(admin, 'GET', `/api/v1/users/${admin.userId}/seals`)
      expect(seals.status, '印鑑一覧').toBe(200)
      const existingSeals = dataOf<Array<{ sealId: number, displayText: string }>>(seals)
      if (existingSeals.length === 0) {
        const createdSeal = await api(admin, 'POST', `/api/v1/users/${admin.userId}/seals`, { variant: 'LAST_NAME', displayText: '実機試験' })
        expect(createdSeal.status, '試験用印鑑の作成').toBe(201)
        const seal = dataOf<{ sealId: number, displayText: string }>(createdSeal)
        createdSealId = seal.sealId
        sealLabel = seal.displayText
      } else {
        sealLabel = existingSeals[0]!.displayText
      }
      selfId = await createCirculation(admin, target.scope, selfTitle, [member.userId, admin.userId], true)
      created.push(selfId)
      adminId = await createCirculation(admin, target.scope, adminTitle, [member.userId, admin.userId], true)
      created.push(adminId)
      console.log(`[CMP0229] ${target.label} 作成文書: ${created.join(', ')}`)
    })

    test.afterAll(async () => {
      const errors: string[] = []
      try {
        if (admin) {
          for (const id of created) {
            try {
              const state = await getStatus(admin, target.scope, id)
              console.log(`[CMP0229] ${target.label} 文書 ${id}: ${state.circulationStatus ?? state.status}`)
              if (state.circulationStatus === 'ACTIVE') {
                const cancelled = await api(admin, 'POST', `/api/v1/${target.scope.kind}/${target.scope.numericId}/circulations/${id}/cancel`)
                if (cancelled.status !== 200) errors.push(`文書 ${id} 取消: ${cancelled.status}`)
              }
              if (state.status !== 404) {
                const deleted = await api(admin, 'DELETE', `/api/v1/${target.scope.kind}/${target.scope.numericId}/circulations/${id}`)
                if (![200, 204].includes(deleted.status)) errors.push(`文書 ${id} 削除: ${deleted.status}`)
              }
            } catch (e) {
              errors.push(`文書 ${id} 後始末: ${String(e)}`)
            }
          }
          if (createdSealId !== undefined) {
            try {
              const deleted = await api(admin, 'DELETE', `/api/v1/users/${admin.userId}/seals/${createdSealId}`)
              if (![200, 204].includes(deleted.status)) errors.push(`印鑑 ${createdSealId} 削除: ${deleted.status}`)
            } catch (e) {
              errors.push(`印鑑 ${createdSealId} 後始末: ${String(e)}`)
            }
          }
          if (member) {
            try { await removeOrgMemberIfAdded(admin, member, membership) }
            catch (e) { errors.push(`組織参加の後始末: ${String(e)}`) }
          }
        }
      } finally {
        await admin?.ctx.close()
        await member?.ctx.close()
      }
      expect(errors, '後始末の失敗').toEqual([])
    })

    test('一般会員は他人をスキップできず、自分の確認操作後に状態が更新される', async () => {
      const page = member.page
      await openListDirect(page, target.scope)
      const detail = await openDetail(page, selfTitle)
      await expect(detail.getByTestId(`skip-recipient-${admin.userId}`)).toHaveCount(0)
      await detail.getByTestId('skip-self').click()
      await expect(detail.getByText('自分の回覧をスキップしますか？')).toBeVisible()
      await detail.getByRole('button', { name: 'キャンセル', exact: true }).click()
      await expect(detail.getByTestId('skip-confirm')).toHaveCount(0)
      await detail.getByTestId('skip-self').click()
      const response = page.waitForResponse(r => r.url().endsWith(`/circulations/${selfId}/stamp/skip`) && r.request().method() === 'POST')
      await detail.getByTestId('skip-confirm').click()
      expect((await response).status()).toBe(200)
      await expect(detail.getByTestId('skip-self')).toHaveCount(0)
      await expect(detail.getByText('スキップ', { exact: true })).toBeVisible()
      expect((await getStatus(admin, target.scope, selfId)).circulationStatus).toBe('ACTIVE')
    })

    test('スキップ後に最後の受信者が押印すると完了する', async () => {
      const page = admin.page
      await openListDirect(page, target.scope)
      const detail = await openDetail(page, selfTitle)
      await detail.getByRole('button', { name: '押印する', exact: true }).click()
      await detail.getByRole('button', { name: sealLabel, exact: true }).first().click({ timeout: 10_000 })
      const response = page.waitForResponse(r => r.url().endsWith(`/circulations/${selfId}/stamp`) && r.request().method() === 'POST')
      await detail.getByRole('button', { name: '押印', exact: true }).click({ timeout: 10_000 })
      expect((await response).status()).toBe(200)
      await expect(detail.getByText('完了', { exact: true })).toBeVisible()
      expect((await getStatus(admin, target.scope, selfId)).circulationStatus).toBe('COMPLETED')
    })

    test('管理者は理由を確認して他の受信者をスキップし、最後の本人スキップで完了する', async () => {
      const page = admin.page
      await openListDirect(page, target.scope)
      const detail = await openDetail(page, adminTitle)
      await detail.getByTestId(`skip-recipient-${member.userId}`).click()
      const confirm = detail.getByTestId('skip-confirm')
      const reason = detail.getByTestId('skip-reason')
      await expect(confirm).toBeDisabled()
      await reason.fill('   ')
      await expect(confirm).toBeDisabled()
      await reason.fill('a'.repeat(256))
      await expect(confirm).toBeDisabled()
      await reason.fill('  休職中のため  ')
      await expect(confirm).toBeEnabled()
      const response = page.waitForResponse(r => r.url().endsWith(`/circulations/${adminId}/recipients/${member.userId}/skip`) && r.request().method() === 'POST')
      await confirm.click()
      const res = await response
      expect(res.status()).toBe(200)
      expect(res.request().postDataJSON()).toEqual({ reason: '休職中のため' })
      await expect(detail.getByTestId(`skip-recipient-${member.userId}`)).toHaveCount(0)
      expect((await getStatus(admin, target.scope, adminId)).circulationStatus).toBe('ACTIVE')
      await detail.getByTestId('skip-self').click()
      const finalResponse = page.waitForResponse(r => r.url().endsWith(`/circulations/${adminId}/stamp/skip`) && r.request().method() === 'POST')
      await detail.getByTestId('skip-confirm').click()
      expect((await finalResponse).status()).toBe(200)
      await expect(detail.getByText('完了', { exact: true })).toBeVisible()
      await expect(detail.getByTestId('skip-self')).toHaveCount(0)
      expect((await getStatus(admin, target.scope, adminId)).circulationStatus).toBe('COMPLETED')
    })
  })
}
