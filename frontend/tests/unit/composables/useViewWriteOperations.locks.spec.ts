/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 同一対象ロックの解放。hold の全種類 × 書き込みの結末 × 再取得の成否を表で固定する。
 *
 * 不変条件: どのロックも ①結末の確定 ②再取得の反映 ③持ち主の破棄・スコープ離脱 のいずれかで解放される。持ち主の無い
 * ロック（`foreign`・取り直さない画面の `refetch`）は、値を持つ画面の `fetchLatest` が解放経路で、同じ対象の失敗を
 * 繰り返しても 1 件を超えない。
 */
import { defineComponent, h, nextTick, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import {
  observeGroupList,
  resetViewWriteLocks,
  useViewWriteOperations,
  viewTargetKeys,
  viewWriteRegistrySizes,
  type ReloadResult,
  type ViewWriteRequest,
} from '~/composables/useViewWriteOperations'
import { apiError } from '../helpers/extendedScopeApi'

const warn = vi.hoisted(() => vi.fn())
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn, info: vi.fn() }))

const scopeId = ref(1)
const reload = { result: 'applied' as ReloadResult }
const target = () => viewTargetKeys.group({ type: 'team', id: 1 }, 1)

type Writes = ReturnType<typeof useViewWriteOperations>
async function mountWrites(reloadOnSuccess: boolean) {
  let writes!: Writes
  const wrapper = await mountSuspended(defineComponent({
    setup() {
      writes = useViewWriteOperations({
        reloading: () => false,
        reloadSince: async () => reload.result,
        scope: () => ({ type: 'team', id: scopeId.value }),
        reloadOnSuccess,
      })
      return () => h('div')
    },
  }))
  return { wrapper, writes }
}

type Outcome = 'success' | 'notSent' | 'unknown' | 'rejected'
const sent = vi.fn()
function request(hold: ViewWriteRequest['hold'], outcome: Outcome): ViewWriteRequest {
  return {
    target: target(),
    hold,
    sendable: () => 'target',
    verify: outcome === 'notSent' ? async () => { throw new Error('verify failed') } : undefined,
    write: async () => {
      sent()
      if (outcome === 'unknown') throw apiError(500, 'COMMON_999')
      if (outcome === 'rejected') throw apiError(400, 'COMMON_001')
    },
    onSuccess: () => {},
    onFailure: () => {},
  }
}
async function settle() {
  await flushPromises()
  await nextTick()
  await flushPromises()
}

beforeEach(() => {
  resetViewWriteLocks()
  sent.mockReset()
  warn.mockReset()
  scopeId.value = 1
  reload.result = 'applied'
})

/** [hold, reloadOnSuccess, 結末, 再取得, 操作の後に残るロック, 残ったロックの解放経路] */
const TABLE = [
  ['write', true, 'success', 'applied', 0, null],
  ['write', true, 'success', 'failed', 0, null],
  ['write', true, 'notSent', 'applied', 0, null],
  ['write', true, 'rejected', 'applied', 0, null],
  ['write', true, 'unknown', 'applied', 0, null],
  ['write', true, 'unknown', 'failed', 1, 'dispose'],
  ['write', false, 'success', 'applied', 0, null],
  ['write', false, 'notSent', 'applied', 0, null],
  ['write', false, 'rejected', 'applied', 0, null],
  ['write', false, 'unknown', 'applied', 0, null],
  ['write', false, 'unknown', 'failed', 1, 'dispose'],
  ['refetch', true, 'success', 'applied', 0, null],
  ['refetch', true, 'success', 'failed', 1, 'dispose'],
  ['refetch', true, 'notSent', 'applied', 0, null],
  ['refetch', true, 'rejected', 'applied', 0, null],
  ['refetch', true, 'unknown', 'applied', 0, null],
  ['refetch', true, 'unknown', 'failed', 1, 'dispose'],
  ['refetch', false, 'success', 'applied', 1, 'fetchLatest'],
  ['refetch', false, 'notSent', 'applied', 0, null],
  ['refetch', false, 'rejected', 'applied', 0, null],
  ['refetch', false, 'unknown', 'applied', 1, 'fetchLatest'],
  ['refetch', false, 'unknown', 'failed', 1, 'fetchLatest'],
  ['foreign', true, 'success', 'applied', 1, 'fetchLatest'],
  ['foreign', true, 'notSent', 'applied', 0, null],
  ['foreign', true, 'rejected', 'applied', 1, 'fetchLatest'],
  ['foreign', true, 'unknown', 'applied', 1, 'fetchLatest'],
  ['foreign', true, 'unknown', 'failed', 1, 'fetchLatest'],
] as const

describe('ロックの解放（hold × 結末 × 再取得）', () => {
  it.each(TABLE)('%s（取り直す画面 %s）× %s × 再取得 %s', async (hold, reloadOnSuccess, outcome, result, left, exit) => {
    reload.result = result
    const { wrapper, writes } = await mountWrites(reloadOnSuccess)
    await writes.run(request(hold, outcome))
    await settle()
    expect(viewWriteRegistrySizes()).toMatchObject({ locks: left, writing: 0, unsettled: 0 })

    // 同じ対象で繰り返しても、溜まらない。
    await writes.run(request(hold, outcome))
    await settle()
    expect(viewWriteRegistrySizes().locks).toBeLessThanOrEqual(1)

    if (exit === 'fetchLatest') await writes.fetchLatest(target(), async () => ({}), () => false)
    wrapper.unmount()
    expect(viewWriteRegistrySizes()).toMatchObject({ locks: 0, writing: 0, unsettled: 0 })
  })
})

describe('値を持たない書き込み（write）の結果待ちのロック', () => {
  async function unconfirmed() {
    reload.result = 'failed'
    const mounted = await mountWrites(true)
    await mounted.writes.run(request('write', 'unknown'))
    await settle()
    return mounted
  }

  it('取り直せるまで次の書き込みを送らず、取り直せた時点で解放する', async () => {
    const { writes } = await unconfirmed()
    await writes.run(request('write', 'success'))
    expect(sent).toHaveBeenCalledTimes(1)
    expect(viewWriteRegistrySizes().locks).toBe(1)

    reload.result = 'applied'
    await writes.run(request('write', 'success'))
    expect(sent).toHaveBeenCalledTimes(1)
    expect(viewWriteRegistrySizes().locks).toBe(0)

    await writes.run(request('write', 'success'))
    expect(sent).toHaveBeenCalledTimes(2)
  })

  it('スコープを離れたら解放する', async () => {
    await unconfirmed()
    scopeId.value = 2
    await settle()
    expect(viewWriteRegistrySizes().locks).toBe(0)
  })

  it('応答待ちの間にスコープを離れ、結果が分からなくても残さない', async () => {
    reload.result = 'failed'
    const { writes } = await mountWrites(true)
    let fail!: () => void
    const running = writes.run({
      ...request('write', 'success'),
      write: () => new Promise((_, rejected) => { fail = () => rejected(apiError(500, 'COMMON_999')) }),
    })
    await settle()
    scopeId.value = 2
    await settle()
    expect(viewWriteRegistrySizes()).toMatchObject({ locks: 1, writing: 1 })
    fail()
    await running
    await settle()
    expect(viewWriteRegistrySizes()).toMatchObject({ locks: 0, writing: 0 })
  })
})

describe('再同期だけで終わる操作は、知らせる', () => {
  it.each([
    ['applied', 'extended_scope.resynced_retry'],
    ['failed', 'extended_scope.resync_failed'],
  ] as const)('再取得 %s: 送らずに理由を知らせる', async (result, key) => {
    reload.result = 'failed'
    const { writes } = await mountWrites(true)
    await writes.run(request('write', 'unknown'))
    await settle()
    warn.mockReset()

    reload.result = result
    await writes.run(request('write', 'success'))
    expect(sent).toHaveBeenCalledTimes(1)
    const { t, te } = useNuxtApp().$i18n
    expect(te(key)).toBe(true)
    expect(warn).toHaveBeenCalledWith(t(key))
  })
})

describe('結果待ちの印は、書き込みより後に始めた一覧の取得で解消する', () => {
  const scopes = ['team#1:groups']
  async function mountListed() {
    let writes!: Writes
    await mountSuspended(defineComponent({
      setup() {
        writes = useViewWriteOperations({
          reloading: () => false,
          reloadSince: async () => 'failed',
          scope: () => ({ type: 'team', id: 1 }),
          listScopes: () => scopes,
        })
        return () => h('div')
      },
    }))
    return writes
  }

  it.each([
    ['後に始めた同じ一覧の取得', scopes, false, 2],
    ['後に始めた別の一覧の取得', ['team#2:groups'], false, 1],
    ['書き込みの前に始めた取得', scopes, true, 1],
  ] as const)('%s', async (_, fetched, startedBefore, writesSent) => {
    const writes = await mountListed()
    let answer!: () => void
    const early = startedBefore ? observeGroupList([...fetched], () => new Promise<void>((resolve) => { answer = resolve })) : null
    await writes.run(request('write', 'unknown'))
    await settle()
    if (early) {
      answer()
      await early
    }
    else {
      await observeGroupList([...fetched], async () => {})
    }
    await writes.run(request('write', 'success'))
    expect(sent).toHaveBeenCalledTimes(writesSent)
  })
})
