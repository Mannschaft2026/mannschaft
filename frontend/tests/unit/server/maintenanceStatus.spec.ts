import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMaintenanceStatusReader, type PublicMaintenanceStatus } from '../../../server/utils/maintenanceStatus'

/**
 * CMP-261224-2207 AC-29: 公開ページの SSR でも案内を出す。全利用者の SSR がサーバー1つの IP から公開 API を呼ぶと
 * レート制限（未ログイン 300回/分/IP）に当たるため、SSR 側は短時間キャッシュして呼び出しを束ねる。
 */
const TTL = 5_000
const DEADLINE = 2_500
const STOPPED: PublicMaintenanceStatus = { mode: 'MAINTENANCE', upcoming: [] }
const NORMAL: PublicMaintenanceStatus = { mode: 'NORMAL', upcoming: [] }

function setup() {
  let now = 1_000_000
  const fetchStatus = vi.fn<() => Promise<PublicMaintenanceStatus | undefined>>().mockResolvedValue(STOPPED)
  const logFailure = vi.fn()
  const read = createMaintenanceStatusReader({ fetchStatus, now: () => now, ttlMs: TTL, deadlineMs: DEADLINE, logFailure })
  return { read, fetchStatus, logFailure, advance: (ms: number) => { now += ms } }
}

describe('SSR のメンテナンス状態の読み取り', () => {
  it('同時の 400 要求でも公開 API は 1 回しか呼ばず、全要求が同じ状態を受け取る', async () => {
    const { read, fetchStatus } = setup()
    const results = await Promise.all(Array.from({ length: 400 }, () => read()))
    expect(results.every((r) => r?.mode === 'MAINTENANCE')).toBe(true)
    expect(fetchStatus).toHaveBeenCalledTimes(1)
  })

  it('期限内は使い回し、期限が切れたら取り直して復旧が反映される', async () => {
    const { read, fetchStatus, advance } = setup()
    expect((await read())?.mode).toBe('MAINTENANCE')
    fetchStatus.mockResolvedValue(NORMAL)
    advance(TTL - 1)
    expect((await read())?.mode).toBe('MAINTENANCE')
    expect(fetchStatus).toHaveBeenCalledTimes(1)
    advance(1)
    // 古い値を返しつつ裏で取り直す実装も許す。取り直しが済めば新しい状態になる
    await read()
    await vi.waitFor(async () => expect((await read())?.mode).toBe('NORMAL'))
    expect(fetchStatus).toHaveBeenCalledTimes(2)
  })

  it.each([
    ['429', () => Promise.reject(Object.assign(new Error('429'), { statusCode: 429 }))],
    ['5xx', () => Promise.reject(Object.assign(new Error('503'), { statusCode: 503 }))],
    ['通信断', () => Promise.reject(new TypeError('network'))],
    ['壊れた応答', () => Promise.resolve(undefined)],
  ] as const)('%s では直前の状態を保ち、失敗を記録する', async (_label, fail) => {
    const { read, fetchStatus, logFailure, advance } = setup()
    expect((await read())?.mode).toBe('MAINTENANCE')
    fetchStatus.mockImplementation(fail)
    advance(TTL)
    await read()
    await vi.waitFor(() => expect(fetchStatus).toHaveBeenCalledTimes(2))
    expect((await read())?.mode).toBe('MAINTENANCE')
    expect(logFailure).toHaveBeenCalled()
  })

  it('一度も取れていないときは null（描画は止めない）で、次の期限後に取り直す', async () => {
    const { read, fetchStatus, logFailure, advance } = setup()
    fetchStatus.mockRejectedValueOnce(new TypeError('network'))
    expect(await read()).toBeNull()
    expect(logFailure).toHaveBeenCalledTimes(1)
    advance(TTL)
    await read()
    await vi.waitFor(async () => expect((await read())?.mode).toBe('MAINTENANCE'))
  })
})

describe('決着しない取得（応答後に打ち切られる実行環境）', () => {
  const never = () => new Promise<PublicMaintenanceStatus>(() => {})

  beforeEach(() => {
    vi.useFakeTimers()
  })
  afterEach(() => {
    vi.useRealTimers()
  })

  /** 読み取りの結果を、待ちが抜けたかどうかと一緒に見る。 */
  function track(pending: Promise<PublicMaintenanceStatus | null>) {
    const result: { done: boolean; value?: PublicMaintenanceStatus | null } = { done: false }
    void pending.then((value) => Object.assign(result, { done: true, value }))
    return result
  }

  it('初回の取得が返らなくても待つ側は期限で抜け、次の要求で取り直す', async () => {
    const { read, fetchStatus, logFailure, advance } = setup()
    fetchStatus.mockImplementationOnce(never)
    const first = track(read())
    const joined = track(read())
    advance(DEADLINE)
    await vi.advanceTimersByTimeAsync(DEADLINE)
    expect(first).toEqual({ done: true, value: null })
    expect(joined).toEqual({ done: true, value: null })
    expect(logFailure).toHaveBeenCalledTimes(1)
    advance(TTL)
    await read()
    await vi.advanceTimersByTimeAsync(0)
    expect((await read())?.mode).toBe('MAINTENANCE')
    expect(fetchStatus).toHaveBeenCalledTimes(2)
  })

  it('30秒を過ぎて取り直しを待つ要求も、期限で直前の値を返して抜ける', async () => {
    const { read, fetchStatus, advance } = setup()
    await read()
    fetchStatus.mockImplementation(never)
    advance(30_000)
    const waiting = track(read())
    advance(DEADLINE)
    await vi.advanceTimersByTimeAsync(DEADLINE)
    expect(waiting.done).toBe(true)
    expect(waiting.value?.mode).toBe('MAINTENANCE')
  })

  it('期限のタイマーが動かなくても（打ち切り）、期限を過ぎた次の要求が取り直す', async () => {
    const { read, fetchStatus, advance } = setup()
    fetchStatus.mockImplementationOnce(never)
    void read()
    advance(TTL)
    expect((await read())?.mode).toBe('MAINTENANCE')
    expect(fetchStatus).toHaveBeenCalledTimes(2)
  })

  it('見限った古い取得が後から返っても、新しい値を上書きしない', async () => {
    const { read, fetchStatus, advance } = setup()
    let late: (value: PublicMaintenanceStatus) => void = () => {}
    fetchStatus.mockImplementationOnce(() => new Promise((resolve) => { late = resolve }))
    void read()
    advance(TTL)
    fetchStatus.mockResolvedValue(NORMAL)
    expect((await read())?.mode).toBe('NORMAL')
    late(STOPPED)
    await vi.advanceTimersByTimeAsync(0)
    expect((await read())?.mode).toBe('NORMAL')
  })

  it('裏の取り直しは呼び出し元へ渡し（waitUntil 用）、返らなくても期限で決着する', async () => {
    const { read, fetchStatus, advance } = setup()
    await read()
    fetchStatus.mockImplementation(never)
    advance(TTL)
    const keepAlive = vi.fn<(pending: Promise<unknown>) => void>()
    expect((await read(keepAlive))?.mode).toBe('MAINTENANCE')
    expect(keepAlive).toHaveBeenCalledTimes(1)
    let settled = false
    void keepAlive.mock.calls[0]![0].then(() => { settled = true })
    advance(DEADLINE)
    await vi.advanceTimersByTimeAsync(DEADLINE)
    expect(settled).toBe(true)
  })
})
