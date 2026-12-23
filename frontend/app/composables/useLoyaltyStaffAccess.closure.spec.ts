// @vitest-environment node
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, nextTick, ref, type Ref } from 'vue'
import { useLoyaltyStaffAccess } from './useLoyaltyStaffAccess'

// 先行リリース A4-5 T8（AC-1g・AC-1k）: ロイヤルティは範囲外。閉鎖・未取得・取得失敗の間、範囲外のチーム取得・カタログ取得を撃たない。
// 戦役 Z-A PR5 で運営ロールの救済分岐（チーム取得→カタログ取得で実スコープ権限を確かめる経路）そのものを撤去したため、
// 閉鎖・開放のどちらでも、また状態が遷移しても、ネットワーク取得は 0 件で運営ロールには導線を許可しない。
const mocks = vi.hoisted(() => ({ getTeam: vi.fn(), catalog: vi.fn(), open: null as unknown as Ref<boolean> }))
vi.mock('~/composables/useTeamApi', () => ({ useTeamApi: () => ({ getTeam: mocks.getTeam }) }))
vi.mock('~/composables/useTeamLoyaltyApi', () => ({ useTeamLoyaltyApi: () => ({ catalog: mocks.catalog }) }))
vi.mock('~/composables/useRouteAvailability', () => ({ useExtendedScopeOpen: () => mocks.open }))
vi.stubGlobal('useTeamApi', () => ({ getTeam: mocks.getTeam }))
vi.stubGlobal('useTeamLoyaltyApi', () => ({ catalog: mocks.catalog }))
vi.stubGlobal('useExtendedScopeOpen', () => mocks.open)
vi.stubGlobal('ref', ref)
vi.stubGlobal('computed', computed)

async function settle() {
  for (let i = 0; i < 5; i++) {
    await nextTick()
    await Promise.resolve()
  }
}

function systemAdmin() {
  return useLoyaltyStaffAccess(ref('SYSTEM_ADMIN'), ref(false), () => true)
}

describe('useLoyaltyStaffAccess の閉鎖（AC-1g）', () => {
  beforeEach(() => {
    mocks.open = ref(false)
    mocks.getTeam.mockReset().mockResolvedValue({ data: { numericId: 42 } })
    mocks.catalog.mockReset().mockResolvedValue({})
  })

  it('閉鎖・未取得・取得失敗（open=false）では SYSTEM_ADMIN でもチーム取得・カタログ取得が 0 件で、導線も許可しない', async () => {
    const access = systemAdmin()
    await settle()
    expect(mocks.getTeam).toHaveBeenCalledTimes(0)
    expect(mocks.catalog).toHaveBeenCalledTimes(0)
    expect(access.allowed.value).toBe(false)
  })

  it('開放中でも SYSTEM_ADMIN の救済取得は行わず、許可しない（戦役 Z-A PR5）', async () => {
    mocks.open.value = true
    const access = systemAdmin()
    await settle()
    expect(mocks.getTeam).toHaveBeenCalledTimes(0)
    expect(mocks.catalog).toHaveBeenCalledTimes(0)
    expect(access.allowed.value).toBe(false)
  })
})

describe('useLoyaltyStaffAccess の状態遷移（AC-1k）', () => {
  beforeEach(() => {
    mocks.open = ref(false)
    mocks.getTeam.mockReset().mockResolvedValue({ data: { numericId: 42 } })
    mocks.catalog.mockReset().mockResolvedValue({})
  })

  it('未取得→開放→閉鎖のどの遷移でも取得は 0 件で、許可しない', async () => {
    const access = systemAdmin()
    await settle()
    mocks.open.value = true
    await settle()
    expect(access.allowed.value).toBe(false)
    mocks.open.value = false
    await settle()
    expect(mocks.getTeam).toHaveBeenCalledTimes(0)
    expect(mocks.catalog).toHaveBeenCalledTimes(0)
    expect(access.allowed.value).toBe(false)
  })
})
