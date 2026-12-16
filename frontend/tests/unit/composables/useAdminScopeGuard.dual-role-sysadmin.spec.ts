import { describe, it, expect, beforeEach, vi } from 'vitest'
import { defineComponent, h, type Ref } from 'vue'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'

/**
 * CMP-260902-1016 AC-4（Codex 4 回目検分 P1-b）: 運営兼任者の入口ガード判定。
 *
 * BE の所属一覧（/api/v1/me/teams・/api/v1/me/organizations）は運営兼任者について、対象団体での実際の割当に
 * かかわらず role を SYSTEM_ADMIN（表示用の最強ロール）で返す。これを ADMIN と同順位に扱うと、対象団体では
 * MEMBER の運営兼任者が /admin/* の画面に入れてしまう（SYSTEM_ADMIN 素通し。docs/security/03_role_authority_model.md §3.6）。
 * 所属一覧の role がスコープ内ロールでなければ、対象団体の権限 API（/me/permissions）の scopeAdmin /
 * scopeAdminOrDeputy で実ロールを確かめ、無ければ拒否側に倒す。
 *
 * モックは API 境界（useApi）と navigateTo だけ。
 */
const { apiMock, navigateToMock } = vi.hoisted(() => ({ apiMock: vi.fn(), navigateToMock: vi.fn() }))
vi.mock('~/composables/useApi', () => ({ useApi: () => (url: string, ...args: unknown[]) => apiMock(url, ...args) }))
mockNuxtImport('navigateTo', () => navigateToMock)

const { useAdminScopeGuard } = await import('~/composables/useAdminScopeGuard')

async function settle() {
  for (let i = 0; i < 4; i++) await new Promise(r => setTimeout(r, 0))
}

async function run(minRole: 'ADMIN' | 'DEPUTY_ADMIN') {
  let ready!: Ref<boolean>
  let loadError!: Ref<boolean>
  const C = defineComponent({
    setup() {
      const guard = useAdminScopeGuard(minRole)
      ready = guard.ready
      loadError = guard.loadError
      return () => h('div')
    },
  })
  await mountSuspended(C)
  await settle()
  return { ready, loadError }
}

let permissions: Record<string, unknown> | Error

beforeEach(() => {
  navigateToMock.mockReset()
  useTeamStore().$reset()
  useTeamStore().myTeams = [{ id: 7, slug: 'team-7', role: 'SYSTEM_ADMIN' }] as never
  useScopeStore().setTeamScope(7, 'チーム')
  apiMock.mockReset().mockImplementation((url: string) => {
    if (url === '/api/v1/teams/team-7/me/permissions') {
      if (permissions instanceof Error) return Promise.reject(permissions)
      return Promise.resolve({ data: { roleName: 'SYSTEM_ADMIN', permissions: [], ...permissions } })
    }
    return Promise.resolve({ data: [] })
  })
})

describe('AC-4 Codex4 P1-b: useAdminScopeGuard は運営兼任者を対象団体の実ロールで判定する', () => {
  it('AC-4 Codex4 P1-b: 対象団体では MEMBER の運営兼任者は DEPUTY_ADMIN 必須画面でダッシュボードへ戻す', async () => {
    permissions = { scopeAdmin: false, scopeAdminOrDeputy: false }
    const { ready } = await run('DEPUTY_ADMIN')
    expect(ready.value).toBe(false)
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
  })

  it('AC-4 Codex4 P1-b: 対象団体では DEPUTY_ADMIN の運営兼任者は ADMIN 必須画面（メンバー権限）で戻し、DEPUTY_ADMIN 必須画面は通す', async () => {
    permissions = { scopeAdmin: false, scopeAdminOrDeputy: true }
    expect((await run('ADMIN')).ready.value).toBe(false)
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
    navigateToMock.mockReset()
    expect((await run('DEPUTY_ADMIN')).ready.value).toBe(true)
    expect(navigateToMock).not.toHaveBeenCalled()
  })

  it('AC-4 Codex4 P1-b: 対象団体の ADMIN を兼任する運営者は ADMIN 必須画面を通す', async () => {
    permissions = { scopeAdmin: true, scopeAdminOrDeputy: true }
    expect((await run('ADMIN')).ready.value).toBe(true)
    expect(navigateToMock).not.toHaveBeenCalled()
  })

  it('AC-4 Codex4 P1-b: 実ロールのフィールドが無い応答は拒否側に倒す', async () => {
    permissions = {}
    expect((await run('DEPUTY_ADMIN')).ready.value).toBe(false)
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
  })

  it('AC-4 Codex4 P1-b: 実ロールの確認に失敗したら権限ありに倒さず、追い出さずに loadError を立てる', async () => {
    permissions = new Error('network')
    const { ready, loadError } = await run('DEPUTY_ADMIN')
    expect(ready.value).toBe(false)
    expect(loadError.value).toBe(true)
    expect(navigateToMock).not.toHaveBeenCalled()
  })
})
