// @vitest-environment node
// 戦役Z-B 試練 S16: サポート閲覧ストア。閲覧開始で有効になり、期限で自動的に無効になり、
// 終了時は BE の sessions/end を呼んで本人の取得結果（useAsyncData）を消す。useState は全読み込みで捨てる（ALIC-1）。
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useSupportAccessStore } from '~/stores/useSupportAccessStore'

const api = vi.fn()
const clearNuxtData = vi.fn()
const clearNuxtState = vi.fn()
vi.mock('~/composables/useApi', () => ({ useApi: () => api }))

const NOW = new Date('2026-11-26T12:00:00Z')
const SESSION = {
  grantId: '0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b',
  targetUserId: 42,
  targetDisplayName: '本人',
  expiresAt: new Date(NOW.getTime() + 5 * 60 * 60 * 1000).toISOString(),
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.useFakeTimers()
  vi.setSystemTime(NOW)
  api.mockReset()
  api.mockResolvedValue({})
  clearNuxtData.mockReset()
  clearNuxtState.mockReset()
  vi.stubGlobal('useApi', () => api)
  vi.stubGlobal('clearNuxtData', clearNuxtData)
  vi.stubGlobal('clearNuxtState', clearNuxtState)
})
afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('戦役Z-B S16 useSupportAccessStore', () => {
  it('S16 初期状態は閲覧中でない', () => {
    const store = useSupportAccessStore()
    expect(store.isActive).toBe(false)
    expect(store.grantId).toBeNull()
  })

  it('S16 閲覧開始の応答で閲覧中になり、対象者・期限・残り秒数を持つ', () => {
    const store = useSupportAccessStore()
    store.startSession(SESSION)
    expect(store.isActive).toBe(true)
    expect(store.grantId).toBe(SESSION.grantId)
    expect(store.targetUserId).toBe(42)
    expect(store.targetDisplayName).toBe('本人')
    expect(store.remainingSeconds).toBe(5 * 60 * 60)
  })

  it('S16 期限を過ぎたら閲覧中でなくなる（24時間を超えて続かない）', () => {
    const store = useSupportAccessStore()
    store.startSession(SESSION)
    vi.setSystemTime(new Date(NOW.getTime() + 5 * 60 * 60 * 1000 + 1000))
    expect(store.isActive).toBe(false)
    expect(store.remainingSeconds).toBe(0)
  })

  it('S16 終了で BE の sessions/end を POST し、状態と本人の取得結果（useAsyncData）を消す', async () => {
    const store = useSupportAccessStore()
    store.startSession(SESSION)
    clearNuxtData.mockReset()
    await store.endSession()
    expect(api).toHaveBeenCalledWith(
      `/api/v1/system-admin/support-access/grants/${SESSION.grantId}/sessions/end`,
      expect.objectContaining({ method: 'POST' }),
    )
    expect(store.isActive).toBe(false)
    expect(store.grantId).toBeNull()
    expect(clearNuxtData).toHaveBeenCalled()
  })

  // アリシゼーション ALIC-1: 終了で画面全体の useState をその場で消すと、常駐する部品（エラー報告など）が undefined を
  // 読んで例外を出す。本人の画面を描くために読み込んだ useState は、終了後に必ず行う全読み込みで捨てる
  // （useSupportAccessEndViewing。全読み込みが行われることはバナーの試練で確かめる）。
  it('ALIC-1 終了は画面全体の useState をその場で消さない（全読み込みで捨てる）', async () => {
    const store = useSupportAccessStore()
    store.startSession(SESSION)
    await store.endSession()
    expect(clearNuxtState).not.toHaveBeenCalled()
  })

  it('ALIC-1 終了を始めたら ending が立ち（期限切れ・取消の知らせと区別する）、次の閲覧開始で下りる', async () => {
    const store = useSupportAccessStore()
    store.startSession(SESSION)
    expect(store.ending).toBe(false)
    const ended = store.endSession()
    expect(store.ending).toBe(true)
    await ended
    expect(store.ending).toBe(true)
    store.startSession(SESSION)
    expect(store.ending).toBe(false)
  })

  it('S16 BE の終了が失敗しても手元の閲覧状態とキャッシュは必ず消す（本人データを運営画面に残さない）', async () => {
    api.mockRejectedValueOnce(new Error('network'))
    const store = useSupportAccessStore()
    store.startSession(SESSION)
    // BE 失敗を呼び出し側へ伝えるか（reject）は実装に委ね、手元の後始末だけを検査する
    const outcome = await store.endSession().then(() => 'resolved', (e: unknown) => e)
    expect(outcome === 'resolved' || outcome instanceof Error).toBe(true)
    expect(store.isActive).toBe(false)
    expect(clearNuxtData).toHaveBeenCalled()
  })
})

describe('戦役Z-B SA-12 useSupportAccessStore BE 側で無効になった許可の後始末（expireLocally）', () => {
  it('SA-12 expireLocally で閲覧中でなくなり、本人の取得結果（useAsyncData）を消す。BE の終了は呼ばない', () => {
    const store = useSupportAccessStore()
    store.startSession(SESSION)
    clearNuxtData.mockReset()
    store.expireLocally()
    expect(store.isActive).toBe(false)
    expect(store.grantId).toBeNull()
    expect(store.remainingSeconds).toBe(0)
    expect(clearNuxtData).toHaveBeenCalled()
    expect(api).not.toHaveBeenCalled()
  })

  it('SA-12 expireLocally は画面全体の useState をその場で消さない（常駐する部品が壊れて画面の更新が止まる。useState は運営画面へ戻る全読み込みで捨てる）', () => {
    const store = useSupportAccessStore()
    store.startSession(SESSION)
    store.expireLocally()
    expect(clearNuxtState).not.toHaveBeenCalled()
  })

  it('SA-12 期限切れ（時計）の経路も同じく、閲覧中でなくなり useState はその場で消さない', () => {
    vi.stubGlobal('window', globalThis)
    const store = useSupportAccessStore()
    store.startSession({ ...SESSION, remainingSeconds: 2 })
    vi.advanceTimersByTime(3000)
    expect(store.isActive).toBe(false)
    expect(store.grantId).toBeNull()
    expect(clearNuxtData).toHaveBeenCalled()
    expect(clearNuxtState).not.toHaveBeenCalled()
  })
})
