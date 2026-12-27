/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 書き込みを送る前の待機（照合・結果不明の後の取り直し・照合が拒否された後の取り直し）は、
 * 条件が失効した時点で解く。古い通信が返らないままでも、閉じられ、保存し直せ、後から届いた応答は何も書き換えない。
 */
import { defineComponent, h, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import {
  providePageFlight,
  resetViewWriteLocks,
  useSavingDialog,
  useViewWriteOperations,
  viewTargetKeys,
  ViewMismatchError,
  type ViewScope,
} from '~/composables/useViewWriteOperations'

const notified = vi.hoisted(() => vi.fn())
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: notified, warn: notified, info: vi.fn() }))
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: async () => [], getPublicFlags: vi.fn() }))

async function settle() {
  for (let i = 0; i < 6; i++) {
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 0))
  }
}

function held<T>(value: T) {
  let answer!: () => void
  let fail!: () => void
  const promise = new Promise<T>((resolve, reject) => {
    answer = () => resolve(value)
    fail = () => reject(Object.assign(new Error('fetch failed'), { name: 'FetchError' }))
  })
  // 待つ側がいない失敗を未処理扱いにしない（待つ側には同じ失敗が届く）。
  promise.catch((error: unknown) => error)
  return { promise, answer, fail }
}

async function mountWriter() {
  const sendable = ref<string | null>('a')
  const reloading = ref(false)
  const scope = ref<ViewScope>({ type: 'team', id: 1 })
  const open = ref(true)
  const reload = { wait: null as null | Promise<unknown> }
  const write = vi.fn().mockResolvedValue(undefined)
  const onFailure = vi.fn()
  const onSuccess = vi.fn()
  let api!: {
    start: (verify?: () => Promise<void>) => Promise<void>
    busy: () => boolean
    saving: () => boolean
    invalidate: () => void
  }
  const Writer = defineComponent({
    setup() {
      const flight = providePageFlight()
      const { saving, whileSaving } = useSavingDialog(flight, open)
      const writes = useViewWriteOperations({
        flight,
        reloading: () => reloading.value,
        reloadSince: async () => {
          await reload.wait
          return 'applied'
        },
        scope: () => scope.value,
      })
      api = {
        start: verify => whileSaving(() => writes.run({
          target: viewTargetKeys.group(scope.value, 1), hold: 'refetch', effect: { kind: 'groupCreate', content: { name: 'g', targetRole: 'MEMBER', permissions: [], knownIds: null } }, sendable: () => sendable.value,
          verify, write, onSuccess, onFailure,
        })),
        busy: () => flight.busy,
        saving: () => saving.value,
        invalidate: writes.invalidate,
      }
      return () => h('div')
    },
  })
  const wrapper = await mountSuspended(Writer)
  return { ...api, wrapper, sendable, reloading, scope, reload, write, onFailure, onSuccess }
}
type Writer = Awaited<ReturnType<typeof mountWriter>>

/** 失効の経路。`restore` は、もう一度送れる状態に戻す。 */
const routes: Record<string, { lapse: (w: Writer) => void, restore?: (w: Writer) => void }> = {
  '送信の条件が崩れる': { lapse: w => w.sendable.value = null, restore: w => w.sendable.value = 'a' },
  '画面の取り直しが始まる': { lapse: w => w.reloading.value = true, restore: w => w.reloading.value = false },
  '対象の切り替え': { lapse: w => w.invalidate() },
  'スコープの離脱': { lapse: w => w.scope.value = { type: 'team', id: 2 } },
  '画面の破棄': { lapse: w => w.wrapper.unmount() },
}

/** 送信前の待機点。`begin` は待機に入るまで進め、古い通信の応答を操作する手段を返す。 */
const waits: Record<string, (w: Writer) => Promise<{ answer: () => void, fail: () => void }>> = {
  '送る直前の照合': async (w) => {
    const old = held(undefined)
    void w.start(() => old.promise)
    await settle()
    return old
  },
  '結果が分からない対象の取り直し': async (w) => {
    w.write.mockRejectedValueOnce(Object.assign(new Error('fetch failed'), { name: 'FetchError' }))
    const old = held(undefined)
    // 1 回目の送信は結果不明になり、その取り直しは失敗のままにする（次の操作が取り直す）。
    const failing = Promise.reject(new Error('reload failed'))
    failing.catch((error: unknown) => error)
    w.reload.wait = failing
    await w.start().catch((error: unknown) => error)
    w.write.mockClear()
    w.onFailure.mockClear()
    w.reload.wait = old.promise
    void w.start()
    await settle()
    return old
  },
  '照合が表示版の違いで止まった後の取り直し': async (w) => {
    const old = held(undefined)
    w.reload.wait = old.promise
    void w.start(() => Promise.reject(new ViewMismatchError()))
    await settle()
    return old
  },
}

const outcomes = ['返らない', '成功', '失敗'] as const
const cases = Object.keys(waits).flatMap(wait =>
  Object.keys(routes).flatMap(route => outcomes.map(outcome => [wait, route, outcome] as const)))

beforeEach(() => {
  resetViewWriteLocks()
  notified.mockReset()
  useFeatureFlagStore().closureState = 'closed'
})

describe('送信前の待機 × 失効の経路', () => {
  it.each(cases)('%s × %s × 古い通信が%s', async (wait, route, outcome) => {
    const w = await mountWriter()
    const old = await waits[wait]!(w)
    routes[route]!.lapse(w)
    await settle()
    // すぐに閉じられ、ページのほかの操作も始められる。
    expect([w.saving(), w.busy()]).toEqual([false, false])
    expect(w.write).not.toHaveBeenCalled()

    const before = [w.onFailure.mock.calls.length, notified.mock.calls.length]
    if (outcome === '成功') old.answer()
    if (outcome === '失敗') old.fail()
    await settle()
    expect(w.write).not.toHaveBeenCalled()
    expect(w.onSuccess).not.toHaveBeenCalled()
    // 結果不明の取り直しは、送信の条件が変わっても同じ対象の画面には結果を知らせる（もう一度の操作を促す）。
    const noticeKept = wait === '結果が分からない対象の取り直し' && !!routes[route]!.restore
    expect(w.onFailure.mock.calls.length).toBe(before[0])
    if (!noticeKept) expect(notified.mock.calls.length).toBe(before[1])

    if (route === '画面の破棄') return
    routes[route]!.restore?.(w)
    w.reload.wait = null
    await w.start(async () => {})
    await settle()
    // 結果不明の対象をまだ確かめられていなければ、1 回目の操作は取り直しだけで、もう一度で送る。
    if (wait === '結果が分からない対象の取り直し' && w.write.mock.calls.length === 0) await w.start(async () => {})
    await settle()
    expect(w.write).toHaveBeenCalledTimes(1)
  })
})
