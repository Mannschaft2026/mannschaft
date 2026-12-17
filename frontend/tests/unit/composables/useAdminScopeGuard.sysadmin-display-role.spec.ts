import { describe, it, expect, beforeEach, vi } from 'vitest'
import { defineComponent, h, type Ref } from 'vue'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'

/**
 * CMP-260902-1016 AC-4（Codex 5 回目検分 P2）: 所属一覧の role が SYSTEM_ADMIN 表示のスコープは部外者と同じく拒否する。
 *
 * SYSTEM_ADMIN は運営専用で、通常のチーム・組織に所属しない（docs/security/03_role_authority_model.md §3.6。2026-12-16
 * マスター裁可）。SYSTEM_ADMIN が同時にスコープ ADMIN / DEPUTY_ADMIN である組み合わせは設計に無いので、兼任を通すための
 * 権限 API 取得・分岐は持たない。スコープ内ロール以外は権限 API を呼ばずに拒否する。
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

beforeEach(() => {
  navigateToMock.mockReset()
  useTeamStore().$reset()
  useTeamStore().myTeams = [{ id: 7, slug: 'team-7', role: 'SYSTEM_ADMIN' }] as never
  useScopeStore().setTeamScope(7, 'チーム')
  apiMock.mockReset().mockResolvedValue({ data: { roleName: 'SYSTEM_ADMIN', permissions: [], scopeAdmin: true, scopeAdminOrDeputy: true } })
})

describe('AC-4 Codex5: useAdminScopeGuard は SYSTEM_ADMIN 表示ロールを部外者と同じく拒否する', () => {
  it.each(['ADMIN', 'DEPUTY_ADMIN'] as const)('AC-4 Codex5: SYSTEM_ADMIN 表示ロールは %s 必須画面で権限 API を呼ばずダッシュボードへ戻す', async (minRole) => {
    const { ready, loadError } = await run(minRole)
    expect(ready.value).toBe(false)
    expect(loadError.value).toBe(false)
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
    expect(apiMock.mock.calls.some(([url]) => String(url).includes('/me/permissions'))).toBe(false)
  })
})
