// @vitest-environment node
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, nextTick, ref, shallowRef, watch, type Ref } from 'vue'
import { useLoyaltyStaffAccess } from './useLoyaltyStaffAccess'

// 先行リリース A4-5 T8（AC-1g・AC-1k）: ロイヤルティは範囲外。
// 閉鎖・未取得・取得失敗（open=false）では、チーム取得もカタログ取得も 0 件。開放が確定したら取り直す。
const mocks = vi.hoisted(() => ({ getTeam: vi.fn(), catalog: vi.fn(), open: null as unknown as Ref<boolean> }))
vi.mock('~/composables/useTeamApi', () => ({ useTeamApi: () => ({ getTeam: mocks.getTeam }) }))
vi.mock('~/composables/useTeamLoyaltyApi', () => ({ useTeamLoyaltyApi: () => ({ catalog: mocks.catalog }) }))
vi.mock('~/composables/useRouteAvailability', () => ({ useExtendedScopeOpen: () => mocks.open }))
vi.stubGlobal('useTeamApi', () => ({ getTeam: mocks.getTeam }))
vi.stubGlobal('useTeamLoyaltyApi', () => ({ catalog: mocks.catalog }))
vi.stubGlobal('useExtendedScopeOpen', () => mocks.open)
vi.stubGlobal('ref', ref)
vi.stubGlobal('computed', computed)
vi.stubGlobal('shallowRef', shallowRef)
vi.stubGlobal('watch', watch)
vi.stubGlobal('onUnmounted', vi.fn())

async function settle() {
  for (let i = 0; i < 5; i++) {
    await nextTick()
    await Promise.resolve()
  }
}

function systemAdmin() {
  return useLoyaltyStaffAccess(ref('team'), ref('SYSTEM_ADMIN'), ref(false), () => true)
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
    await access.refresh()
    expect(mocks.getTeam).toHaveBeenCalledTimes(0)
    expect(mocks.catalog).toHaveBeenCalledTimes(0)
    expect(access.allowed.value).toBe(false)
    expect(access.error.value).toBeNull()
  })

  it('開放中は SYSTEM_ADMIN でチーム取得・カタログ取得を 1 回ずつ行い、許可する（対照）', async () => {
    mocks.open.value = true
    const access = systemAdmin()
    await settle()
    expect(mocks.getTeam).toHaveBeenCalledTimes(1)
    expect(mocks.catalog).toHaveBeenCalledTimes(1)
    expect(access.allowed.value).toBe(true)
  })
})

describe('useLoyaltyStaffAccess の状態遷移（AC-1k）', () => {
  beforeEach(() => {
    mocks.open = ref(false)
    mocks.getTeam.mockReset().mockResolvedValue({ data: { numericId: 42 } })
    mocks.catalog.mockReset().mockResolvedValue({})
  })

  it('未取得→開放で、取得を 1 回だけ始めて許可する', async () => {
    const access = systemAdmin()
    await settle()
    expect(mocks.catalog).toHaveBeenCalledTimes(0)
    mocks.open.value = true
    await settle()
    expect(mocks.getTeam).toHaveBeenCalledTimes(1)
    expect(mocks.catalog).toHaveBeenCalledTimes(1)
    expect(access.allowed.value).toBe(true)
  })

  it('未取得→閉鎖が確定しても 0 件のまま', async () => {
    systemAdmin()
    await settle()
    mocks.open.value = false
    await settle()
    expect(mocks.getTeam).toHaveBeenCalledTimes(0)
    expect(mocks.catalog).toHaveBeenCalledTimes(0)
  })

  it('開放→閉鎖で許可を捨て、飛行中のカタログ応答が後から成功しても許可しない', async () => {
    let resolve!: () => void
    mocks.catalog.mockImplementationOnce(() => new Promise<void>((done) => { resolve = done }))
    mocks.open.value = true
    const access = systemAdmin()
    await settle()
    expect(mocks.catalog).toHaveBeenCalledTimes(1)
    mocks.open.value = false
    await settle()
    resolve()
    await settle()
    expect(access.allowed.value).toBe(false)
  })

  it('開放で許可した後に閉鎖へ変わると、許可を取り下げる', async () => {
    mocks.open.value = true
    const access = systemAdmin()
    await settle()
    expect(access.allowed.value).toBe(true)
    mocks.open.value = false
    await settle()
    expect(access.allowed.value).toBe(false)
  })

  it('失敗（5xx）後の再試行は、閉鎖中なら 0 件・開放が確定していれば取り直す', async () => {
    mocks.open.value = true
    mocks.catalog.mockRejectedValueOnce({ statusCode: 500 })
    const access = systemAdmin()
    await settle()
    expect(access.error.value).toEqual({ statusCode: 500 })
    mocks.open.value = false
    await settle()
    expect(access.error.value).toBeNull()
    await access.refresh()
    expect(mocks.catalog).toHaveBeenCalledTimes(1)
    mocks.open.value = true
    await settle()
    await access.refresh()
    expect(access.allowed.value).toBe(true)
  })

  it('チーム取得の応答待ちで閉鎖に変わったら、カタログ取得を 0 件のまま終える', async () => {
    let resolveTeam!: (v: unknown) => void
    mocks.getTeam.mockImplementationOnce(() => new Promise((done) => { resolveTeam = done }))
    mocks.open.value = true
    const access = systemAdmin()
    await settle()
    expect(mocks.getTeam).toHaveBeenCalledTimes(1)
    mocks.open.value = false
    await settle()
    resolveTeam({ data: { numericId: 42 } })
    await settle()
    expect(mocks.catalog).toHaveBeenCalledTimes(0)
    expect(access.allowed.value).toBe(false)
  })
})
