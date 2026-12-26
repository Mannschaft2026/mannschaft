/**
 * 陣 A4-7 T8b（CMP-261217-2355）: 閉鎖キーの状態遷移の表。不変条件は「閉鎖の可能性がある間は閉鎖側」。
 *
 * 状態 = 閉鎖状態 closureState（unknown は「初回の未取得」と「取り直しに失敗した後」の 2 種）× 閉鎖状態の取得が
 * 進行中か。そこへ認証側の公開フラグ（閉鎖キー: 開 / 閉 / キー無し）が届く。
 * 「取り直す」= 進行中の取得を捨てて新しく取得し、結果が出るまで unknown（閉鎖側）。最終状態は新しい取得の結果
 * （開→open / 閉→closed / 失敗→unknown で閉鎖側）。捨てた取得が後から開を返しても反映しない。
 * 「そのまま」= 取り直さない。進行中の取得があればその結果、なければ現在の状態。
 *
 * | # | 状態            | 取得中 | 公開 | 直後の state / isEnabled | 扱い     |
 * |---|-----------------|--------|------|--------------------------|----------|
 * | 1 | open            | なし   | 開   | open / true              | そのまま |
 * | 2 | open            | なし   | 閉   | unknown / false          | 取り直す |
 * | 3 | open            | なし   | 無   | open / true              | そのまま |
 * | 4 | open            | あり   | 開   | open / true              | そのまま |
 * | 5 | open            | あり   | 閉   | unknown / false          | 取り直す |
 * | 6 | open            | あり   | 無   | open / true              | そのまま |
 * | 7 | closed          | なし   | 開   | unknown / false          | 取り直す |
 * | 8 | closed          | なし   | 閉   | closed / false           | そのまま |
 * | 9 | closed          | なし   | 無   | closed / false           | そのまま |
 * |10 | closed          | あり   | 開   | unknown / false          | 取り直す |
 * |11 | closed          | あり   | 閉   | unknown / false          | 取り直す |
 * |12 | closed          | あり   | 無   | closed / false           | そのまま |
 * |13 | unknown（初回） | なし   | 開   | unknown / true           | そのまま |
 * |14 | unknown（初回） | なし   | 閉   | unknown / false          | そのまま |
 * |15 | unknown（初回） | なし   | 無   | unknown / false          | そのまま |
 * |16 | unknown（初回） | あり   | 開   | unknown / true           | そのまま |
 * |17 | unknown（初回） | あり   | 閉   | unknown / false          | 取り直す |
 * |18 | unknown（初回） | あり   | 無   | unknown / false          | そのまま |
 * |19 | unknown（失敗後）| なし  | 開   | unknown / false          | そのまま |
 * |20 | unknown（失敗後）| なし  | 閉   | unknown / false          | そのまま |
 * |21 | unknown（失敗後）| なし  | 無   | unknown / false          | そのまま |
 * |22 | unknown（失敗後）| あり  | 開   | unknown / false          | そのまま |
 * |23 | unknown（失敗後）| あり  | 閉   | unknown / false          | 取り直す |
 * |24 | unknown（失敗後）| あり  | 無   | unknown / false          | そのまま |
 *
 * 完了順序の表。先行の取得 A（初回の取得 load または強制再取得 refresh）を、後続の強制再取得 B（明示の
 * refreshClosureState または公開フラグの食い違い）が追い越す。A・B の呼び出し元はどちらも B の結果を受け取る
 * （成功は解決、失敗は例外。黙って終わる経路は無い）。A の応答・失敗は反映しない。
 *
 * | #  | 先に確定 | A（先行） | B（後続） | 両方の呼び出し元 | 最終状態 |
 * |----|----------|-----------|-----------|------------------|----------|
 * | O1 | A        | 成功      | 成功      | 解決             | B の値   |
 * | O2 | A        | 成功      | 失敗      | 例外             | unknown  |
 * | O3 | A        | 失敗      | 成功      | 解決             | B の値   |
 * | O4 | A        | 失敗      | 失敗      | 例外             | unknown  |
 * | O5 | B        | 成功      | 成功      | 解決             | B の値   |
 * | O6 | B        | 成功      | 失敗      | 例外             | unknown  |
 * | O7 | B        | 失敗      | 成功      | 解決             | B の値   |
 * | O8 | B        | 失敗      | 失敗      | 例外             | unknown  |
 */
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { useFeatureFlagStore } from '~/stores/featureFlags'

const { getAnonymousFlags, getPublicFlags } = vi.hoisted(() => ({ getAnonymousFlags: vi.fn(), getPublicFlags: vi.fn() }))
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags, getPublicFlags }))

const KEY = 'FEATURE_EXTENDED_SCOPE_ENABLED'
type Flags = Array<{ flagKey: string; enabled: boolean }>
const flag = (enabled: boolean): Flags => [{ flagKey: KEY, enabled }]

function deferred() {
  let resolve!: (value: Flags) => void
  let reject!: (reason: Error) => void
  const promise = new Promise<Flags>((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}

type Start = 'open' | 'closed' | 'initial' | 'failed'
type State = 'open' | 'closed' | 'unknown'
type Row = [number, Start, boolean, boolean | null, State, boolean, boolean]

// [#, 状態, 取得中, 公開, 直後の state, 直後の isEnabled, 取り直す]
const ROWS: Row[] = [
  [1, 'open', false, true, 'open', true, false],
  [2, 'open', false, false, 'unknown', false, true],
  [3, 'open', false, null, 'open', true, false],
  [4, 'open', true, true, 'open', true, false],
  [5, 'open', true, false, 'unknown', false, true],
  [6, 'open', true, null, 'open', true, false],
  [7, 'closed', false, true, 'unknown', false, true],
  [8, 'closed', false, false, 'closed', false, false],
  [9, 'closed', false, null, 'closed', false, false],
  [10, 'closed', true, true, 'unknown', false, true],
  [11, 'closed', true, false, 'unknown', false, true],
  [12, 'closed', true, null, 'closed', false, false],
  [13, 'initial', false, true, 'unknown', true, false],
  [14, 'initial', false, false, 'unknown', false, false],
  [15, 'initial', false, null, 'unknown', false, false],
  [16, 'initial', true, true, 'unknown', true, false],
  [17, 'initial', true, false, 'unknown', false, true],
  [18, 'initial', true, null, 'unknown', false, false],
  [19, 'failed', false, true, 'unknown', false, false],
  [20, 'failed', false, false, 'unknown', false, false],
  [21, 'failed', false, null, 'unknown', false, false],
  [22, 'failed', true, true, 'unknown', false, false],
  [23, 'failed', true, false, 'unknown', false, true],
  [24, 'failed', true, null, 'unknown', false, false],
]

/** 行の状態を作り、公開フラグを届ける。old は先に始まった取得、next は取り直し。 */
async function arrange(start: Start, inFlight: boolean, publicOpen: boolean | null) {
  const store = useFeatureFlagStore()
  if (start === 'open' || start === 'closed') store.closureState = start
  if (start === 'failed') {
    getAnonymousFlags.mockRejectedValueOnce(new Error('offline'))
    await expect(store.refreshClosureState()).rejects.toThrow('offline')
    getAnonymousFlags.mockClear()
  }
  const old = deferred()
  const next = deferred()
  let waiting: Promise<unknown> = Promise.resolve()
  if (inFlight) {
    getAnonymousFlags.mockReturnValueOnce(old.promise)
    const call = start === 'open' || start === 'closed' ? store.refreshClosureState() : store.loadClosureState()
    waiting = call.catch((error: unknown) => error)
  }
  getAnonymousFlags.mockReturnValueOnce(next.promise)
  getPublicFlags.mockResolvedValue(publicOpen === null ? [] : flag(publicOpen))
  const publics = store.loadPublicFlags()
  await flushPromises()
  return { store, old, next, waiting, publics }
}

describe('閉鎖キーの状態遷移の表', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    getAnonymousFlags.mockReset()
    getPublicFlags.mockReset()
    vi.spyOn(console, 'error').mockImplementation(() => {})
  })

  it.each(ROWS)('行 %i（%s・取得中 %s・公開 %s）の直後の状態', async (_n, start, inFlight, publicOpen, state, enabled, refetch) => {
    const { store } = await arrange(start, inFlight, publicOpen)
    expect(store.closureState).toBe(state)
    expect(store.isEnabled(KEY)).toBe(enabled)
    expect(getAnonymousFlags).toHaveBeenCalledTimes(Number(inFlight) + Number(refetch))
  })

  const refetchRows = ROWS.filter((row) => row[6]).flatMap((row) =>
    (['開', '閉', '失敗'] as const).map((result) => [row[0], result, row] as const),
  )

  it.each(refetchRows)('行 %i の取り直しが %s: 捨てた取得の開は反映せず、新しい結果に従う', async (_n, result, row) => {
    const [, start, inFlight, publicOpen] = row
    const { store, old, next, waiting, publics } = await arrange(start, inFlight, publicOpen)
    old.resolve(flag(true))
    await flushPromises()
    expect(store.closureState).toBe('unknown')
    expect(store.isEnabled(KEY)).toBe(false)

    if (result === '失敗') next.reject(new Error('offline'))
    else next.resolve(flag(result === '開'))
    await Promise.all([waiting, publics])
    expect(store.closureState).toBe(result === '開' ? 'open' : result === '閉' ? 'closed' : 'unknown')
    expect(store.isEnabled(KEY)).toBe(result === '開')
  })

  it.each(ROWS.filter((row) => row[2] && !row[6]))(
    '行 %i（%s・取得中・公開 %s）はそのまま進行中の結果に従う', async (_n, start, inFlight, publicOpen) => {
      const { store, old, waiting, publics } = await arrange(start, inFlight, publicOpen)
      old.resolve(flag(false))
      await Promise.all([waiting, publics])
      expect(store.closureState).toBe('closed')
      expect(store.isEnabled(KEY)).toBe(false)
    })

  it('捨てた取得が後から失敗しても、新しい結果を壊さない', async () => {
    const { store, old, next, waiting, publics } = await arrange('open', true, false)
    next.resolve(flag(false))
    await publics
    old.reject(new Error('offline'))
    await waiting
    expect(store.closureState).toBe('closed')
  })
})

type Outcome = '成功' | '失敗'
type Order = [string, 'A' | 'B', Outcome, Outcome]
const ORDERS: Order[] = [
  ['O1', 'A', '成功', '成功'],
  ['O2', 'A', '成功', '失敗'],
  ['O3', 'A', '失敗', '成功'],
  ['O4', 'A', '失敗', '失敗'],
  ['O5', 'B', '成功', '成功'],
  ['O6', 'B', '成功', '失敗'],
  ['O7', 'B', '失敗', '成功'],
  ['O8', 'B', '失敗', '失敗'],
]

describe.each([
  ['load', 'refresh'],
  ['load', '公開フラグ'],
  ['refresh', '公開フラグ'],
] as const)('完了順序の表（A=%s / B=%s）', (kindA, kindB) => {
  beforeEach(() => {
    setActivePinia(createPinia())
    getAnonymousFlags.mockReset()
    getPublicFlags.mockReset()
    vi.spyOn(console, 'error').mockImplementation(() => {})
  })

  it.each(ORDERS)('%s: 先に %s が確定（A %s・B %s）', async (_id, first, resultA, resultB) => {
    const a = deferred()
    const b = deferred()
    getAnonymousFlags.mockReturnValueOnce(a.promise).mockReturnValueOnce(b.promise)
    getPublicFlags.mockResolvedValue(flag(false))
    const store = useFeatureFlagStore()
    if (kindA === 'refresh') store.closureState = 'open'
    const settled = (p: Promise<unknown>) => p.then(() => '解決', () => '例外')
    const waiterA = settled(kindA === 'load' ? store.loadClosureState() : store.refreshClosureState())
    // 公開フラグの呼び出し元は取り直しの失敗を例外にせず記録するので、B の呼び出し元は明示の再取得で見る
    let publics: Promise<void> | undefined
    let waiterB: Promise<string>
    if (kindB === '公開フラグ') {
      publics = store.loadPublicFlags()
      await flushPromises()
      waiterB = settled(store.refreshClosureState())
    } else {
      waiterB = settled(store.refreshClosureState())
    }
    expect(getAnonymousFlags).toHaveBeenCalledTimes(2)

    // A は古い開放を返す。B は閉鎖を返す
    const settleA = () => resultA === '成功' ? a.resolve(flag(true)) : a.reject(new Error('A'))
    const settleB = () => resultB === '成功' ? b.resolve(flag(false)) : b.reject(new Error('B'))
    for (const step of first === 'A' ? [settleA, settleB] : [settleB, settleA]) {
      step()
      await flushPromises()
      expect(store.closureState).not.toBe('open')
    }

    const expected = resultB === '成功' ? '解決' : '例外'
    expect(await waiterA).toBe(expected)
    expect(await waiterB).toBe(expected)
    await publics
    expect(store.closureState).toBe(resultB === '成功' ? 'closed' : 'unknown')
    expect(store.isEnabled(KEY)).toBe(false)
  })
})
