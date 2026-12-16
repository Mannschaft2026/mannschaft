import { describe, it, expect, beforeEach, vi } from 'vitest'
import { defineComponent, h, watchEffect } from 'vue'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useAdminAnyScopeGuard, type AdminAnyScopeKind } from '~/composables/useAdminAnyScopeGuard'

/**
 * CMP-261121-2127: スコープ切替に依らない管理ページ（代理入力の3ページ）の入口ガード。
 *
 * テストケース一覧:
 *  AASG-001: 組織の ADMIN / DEPUTY_ADMIN を持つ → 通す（権限あり）
 *  AASG-002: 組織の MEMBER しか持たない → ダッシュボードへ戻す（権限なし）
 *  AASG-003: どの組織にも属さない → 戻す
 *  AASG-004: 他テナントの管理権限（チーム ADMIN）は組織の代理入力に効かない → 戻す
 *  AASG-005: proxy-desk-team は NEIGHBORHOOD/CONDO チームの ADMIN / DEPUTY のみ通す
 *  AASG-006: 一覧の取得に失敗しても権限ありと見なさず戻す（fail closed）
 *  AASG-007: ready は通ったときだけ true（本文を v-if で隠すための戻り値）
 */

const navigateToMock = vi.hoisted(() => vi.fn())
mockNuxtImport('navigateTo', () => navigateToMock)

async function run(kind: AdminAnyScopeKind) {
  let ready = false
  const C = defineComponent({
    setup() {
      const guard = useAdminAnyScopeGuard(kind)
      watchEffect(() => { ready = guard.ready.value })
      return () => h('div')
    },
  })
  await mountSuspended(C)
  await new Promise((r) => setTimeout(r, 0))
  await new Promise((r) => setTimeout(r, 0))
  return ready
}

function setOrgs(orgs: Array<{ id: number; role: string }>) {
  const store = useOrganizationStore()
  store.myOrganizations = orgs as never
  vi.spyOn(store, 'fetchMyOrganizations').mockResolvedValue(undefined as never)
}
function setTeams(teams: Array<{ id: number; role: string; template?: string }>) {
  const store = useTeamStore()
  store.myTeams = teams as never
  vi.spyOn(store, 'fetchMyTeams').mockResolvedValue(undefined as never)
}

beforeEach(() => {
  navigateToMock.mockReset()
  setOrgs([{ id: 1, role: 'MEMBER' }])
  setTeams([])
})

describe('useAdminAnyScopeGuard', () => {
  it('AASG-001: 組織の ADMIN / DEPUTY_ADMIN を持てば通す', async () => {
    for (const role of ['ADMIN', 'DEPUTY_ADMIN']) {
      navigateToMock.mockReset()
      setOrgs([
        { id: 1, role: 'MEMBER' },
        { id: 2, role },
      ])
      await run('organization')
      expect(navigateToMock).not.toHaveBeenCalled()
    }
  })

  it('AASG-002: 組織の MEMBER しか持たなければダッシュボードへ戻す', async () => {
    await run('organization')
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
  })

  it('AASG-003: どの組織にも属さなければ戻す', async () => {
    setOrgs([])
    await run('organization')
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
  })

  it('AASG-004: チームの管理権限は組織の代理入力に効かない', async () => {
    setTeams([{ id: 5, role: 'ADMIN', template: 'CONDO' }])
    await run('organization')
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
  })

  it('AASG-005: proxy-desk-team は NEIGHBORHOOD/CONDO チームの ADMIN / DEPUTY のみ通す', async () => {
    setTeams([{ id: 5, role: 'DEPUTY_ADMIN', template: 'CONDO' }])
    await run('proxy-desk-team')
    expect(navigateToMock).not.toHaveBeenCalled()

    setTeams([
      { id: 6, role: 'ADMIN', template: 'SPORTS' },
      { id: 7, role: 'MEMBER', template: 'CONDO' },
    ])
    await run('proxy-desk-team')
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
  })

  it('AASG-006: 一覧の取得に失敗しても権限ありと見なさない', async () => {
    const store = useOrganizationStore()
    store.myOrganizations = [] as never
    vi.spyOn(store, 'fetchMyOrganizations').mockRejectedValue(new Error('network'))
    await run('organization')
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
  })

  it('AASG-007: ready は通ったときだけ true', async () => {
    setOrgs([{ id: 2, role: 'ADMIN' }])
    expect(await run('organization')).toBe(true)
    setOrgs([{ id: 1, role: 'MEMBER' }])
    expect(await run('organization')).toBe(false)
  })
})
