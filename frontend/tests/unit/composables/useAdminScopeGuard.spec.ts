import { describe, it, expect, beforeEach, vi } from 'vitest'
import { defineComponent, h, ref, type Ref } from 'vue'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useAdminScopeGuard, whenAdminGuardReady } from '~/composables/useAdminScopeGuard'

/**
 * CMP-261121-2127: スコープ連動の入口ガード（useAdminScopeGuard）の判定と ready フラグ。
 * 判定が済むまで ready は false（本文を出さず・読み込みを走らせない）。通ったときだけ true。
 *
 * テストケース一覧:
 *  ASG-001: 権限あり（チーム ADMIN）→ ready=true・戻さない
 *  ASG-002: 権限なし（チーム MEMBER）→ ready=false・ダッシュボードへ戻す
 *  ASG-003: 他テナント（所属していないチーム ID）→ ready=false・戻す
 *  ASG-004: DEPUTY_ADMIN は最低ロール ADMIN（member-permissions）では戻される
 *  ASG-005: 個人スコープは対象外 → ready=true・戻さない
 *  ASG-006: 所属一覧の取得失敗でも権限ありに倒さない（ready=false）
 *  ASG-007: whenAdminGuardReady は ready が true になるまで load を呼ばない
 *  ASG-008: スコープ切替で再判定中は ready=false に戻り、拒否なら load されない
 */

const navigateToMock = vi.hoisted(() => vi.fn())
mockNuxtImport('navigateTo', () => navigateToMock)

async function settle() {
  await new Promise((r) => setTimeout(r, 0))
  await new Promise((r) => setTimeout(r, 0))
}

async function run(minRole: 'ADMIN' | 'DEPUTY_ADMIN', load = vi.fn()) {
  let ready!: Ref<boolean>
  const C = defineComponent({
    setup() {
      ready = useAdminScopeGuard(minRole).ready
      whenAdminGuardReady(ready, load)
      return () => h('div')
    },
  })
  await mountSuspended(C)
  await settle()
  return { ready, load }
}

function setTeams(teams: Array<{ id: number; role: string }>, fail = false) {
  const store = useTeamStore()
  store.myTeams = teams as never
  const spy = vi.spyOn(store, 'fetchMyTeams')
  if (fail) spy.mockRejectedValue(new Error('network'))
  else spy.mockResolvedValue(undefined as never)
}

beforeEach(() => {
  navigateToMock.mockReset()
  useScopeStore().setTeamScope(7, 'チーム')
  setTeams([{ id: 7, role: 'ADMIN' }])
})

describe('useAdminScopeGuard', () => {
  it('ASG-001: 権限ありなら ready=true で戻さない', async () => {
    const { ready, load } = await run('DEPUTY_ADMIN')
    expect(ready.value).toBe(true)
    expect(navigateToMock).not.toHaveBeenCalled()
    expect(load).toHaveBeenCalledTimes(1)
  })

  it('ASG-002: 権限なし（MEMBER）なら ready=false でダッシュボードへ戻し、load を呼ばない', async () => {
    setTeams([{ id: 7, role: 'MEMBER' }])
    const { ready, load } = await run('DEPUTY_ADMIN')
    expect(ready.value).toBe(false)
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
    expect(load).not.toHaveBeenCalled()
  })

  it('ASG-003: 他テナント（所属していないチーム）なら戻し、load を呼ばない', async () => {
    setTeams([{ id: 99, role: 'ADMIN' }])
    const { ready, load } = await run('DEPUTY_ADMIN')
    expect(ready.value).toBe(false)
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
    expect(load).not.toHaveBeenCalled()
  })

  it('ASG-004: DEPUTY_ADMIN は最低ロール ADMIN では戻される', async () => {
    setTeams([{ id: 7, role: 'DEPUTY_ADMIN' }])
    const { ready, load } = await run('ADMIN')
    expect(ready.value).toBe(false)
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
    expect(load).not.toHaveBeenCalled()
  })

  it('ASG-005: 個人スコープは対象外（ready=true・戻さない）', async () => {
    useScopeStore().setPersonalScope()
    setTeams([])
    const { ready } = await run('DEPUTY_ADMIN')
    expect(ready.value).toBe(true)
    expect(navigateToMock).not.toHaveBeenCalled()
  })

  it('ASG-006: 所属一覧の取得に失敗しても権限ありに倒さない', async () => {
    setTeams([], true)
    const { ready, load } = await run('DEPUTY_ADMIN')
    expect(ready.value).toBe(false)
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
    expect(load).not.toHaveBeenCalled()
  })

  it('ASG-007: whenAdminGuardReady は ready=true になるまで load を呼ばない', async () => {
    const ready = ref(false)
    const load = vi.fn()
    const C = defineComponent({
      setup() {
        whenAdminGuardReady(ready, load)
        return () => h('div')
      },
    })
    await mountSuspended(C)
    await settle()
    expect(load).not.toHaveBeenCalled()
    ready.value = true
    await settle()
    expect(load).toHaveBeenCalledTimes(1)
  })

  it('ASG-008: スコープ切替で再判定中は ready=false に戻り、拒否なら load されない', async () => {
    const { ready, load } = await run('DEPUTY_ADMIN')
    expect(ready.value).toBe(true)
    load.mockClear()
    // 切替先は MEMBER しか持たないチーム。
    setTeams([
      { id: 7, role: 'ADMIN' },
      { id: 8, role: 'MEMBER' },
    ])
    useScopeStore().setTeamScope(8, '別チーム')
    await settle()
    expect(ready.value).toBe(false)
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
    expect(load).not.toHaveBeenCalled()
  })
})
