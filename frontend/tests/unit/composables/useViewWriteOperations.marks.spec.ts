/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 「結末 × hold → 印の扱い」。
 *
 * 不変条件: 引き継ぎの印を新しく作るのは、BE の状態が変わった可能性があるとき（成功・結果不明・照合で値が違うと分かった）
 * だけ。確定した拒否と送らなかった書き込みは、前からある印を保つだけで新しく作らない。
 */
import { defineComponent, h, nextTick } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import {
  resetViewWriteLocks,
  StaleBaselineError,
  useViewWriteOperations,
  viewTargetKeys,
  viewWriteRegistrySizes,
  type ReloadResult,
  type ViewWriteRequest,
} from '~/composables/useViewWriteOperations'
import { apiError } from '../helpers/extendedScopeApi'

mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))

type Writes = ReturnType<typeof useViewWriteOperations>
async function mountPart(reloadOnSuccess: boolean) {
  let writes!: Writes
  const wrapper = await mountSuspended(defineComponent({
    setup() {
      writes = useViewWriteOperations({
        reloading: () => false,
        reloadSince: async (): Promise<ReloadResult> => 'applied',
        scope: () => ({ type: 'team', id: 1 }),
        reloadOnSuccess,
      })
      return () => h('div')
    },
  }))
  return { writes, wrapper }
}
const mountWrites = async (reloadOnSuccess: boolean) => (await mountPart(reloadOnSuccess)).writes

type Outcome = 'success' | 'unknown' | 'rejected' | 'closureRejected' | 'notSent' | 'outdated'
type Hold = ViewWriteRequest['hold']
const member = (userId: number) => viewTargetKeys.memberAssignment({ type: 'team', id: 1 }, userId)

function request(hold: Hold, outcome: Outcome, userId = 42): ViewWriteRequest {
  return {
    target: member(userId),
    hold,
    effect: { kind: 'groupCreate', content: { name: 'g', targetRole: 'MEMBER', permissions: [], knownIds: null } },
    sendable: () => 'target',
    verify: outcome === 'notSent'
      ? async () => { throw new Error('verify failed') }
      : outcome === 'outdated' ? async () => { throw new StaleBaselineError('target') } : undefined,
    write: async () => {
      if (outcome === 'unknown') throw apiError(500, 'COMMON_999')
      if (outcome === 'rejected') throw apiError(404, 'COMMON_002')
      if (outcome === 'closureRejected') throw apiError(409, 'FEATURE_GATE_002')
    },
    onSuccess: () => {},
    onFailure: () => {},
  }
}
async function run(writes: Writes, hold: Hold, outcome: Outcome, userId?: number) {
  await writes.run(request(hold, outcome, userId))
  await flushPromises()
  await nextTick()
  await flushPromises()
}

beforeEach(() => resetViewWriteLocks())

/**
 * 値を持たない画面（`reloadOnSuccess: false`）。印が残れば取り直されるまで消えない。
 * [hold, 結末, 前の印が無いときに残る印, 前の印があるときに残る印]
 */
const TABLE: [Hold, Outcome, number, number][] = [
  ['refetch', 'success', 1, 1],
  ['refetch', 'unknown', 1, 1],
  ['refetch', 'outdated', 1, 1],
  ['refetch', 'rejected', 0, 1],
  ['refetch', 'closureRejected', 0, 1],
  ['refetch', 'notSent', 0, 1],
  // 値がどこにも無い追加: 成功すれば取り直すものが無い。
  ['write', 'success', 0, 0],
  ['write', 'rejected', 0, 1],
  ['write', 'closureRejected', 0, 1],
  ['write', 'notSent', 0, 1],
  ['write', 'outdated', 0, 1],
  ['foreign', 'success', 1, 1],
  ['foreign', 'unknown', 1, 1],
  ['foreign', 'rejected', 0, 1],
  ['foreign', 'closureRejected', 0, 1],
  ['foreign', 'notSent', 0, 1],
  ['foreign', 'outdated', 0, 1],
]

describe('結末 × hold → 引き継ぎの印', () => {
  it.each(TABLE)('%s × %s: 新しく %d 件、前の印があれば %d 件', async (hold, outcome, fresh, kept) => {
    const writes = await mountWrites(false)
    await run(writes, hold, outcome)
    expect(viewWriteRegistrySizes()).toMatchObject({ locks: fresh, writing: 0 })

    resetViewWriteLocks()
    await run(writes, 'foreign', 'success')
    expect(viewWriteRegistrySizes().locks).toBe(1)
    await run(writes, hold, outcome)
    expect(viewWriteRegistrySizes()).toMatchObject({ locks: kept, writing: 0 })
  })

  it.each(['refetch', 'write', 'foreign'] as const)('%s: 前の印が無い拒否の後は、書き換わったとみなさない', async (hold) => {
    const writes = await mountWrites(false)
    await run(writes, hold, 'rejected')
    expect(writes.rewrittenElsewhere(member(42))).toBe(false)
  })

  // 閉じた後の拒否は、次の読み込みで取り直す。持ち主のいない画面では印を作らない。
  it.each([
    ['rejected', true, 1], ['closureRejected', true, 1], ['rejected', false, 0], ['closureRejected', false, 0],
  ] as const)('refetch: 閉じた後の %s（取り直す画面 %s）の印は %d 件で、画面の破棄で消える', async (outcome, reloadOnSuccess, left) => {
    let release!: () => void
    const gate = new Promise<void>((resolve) => { release = resolve })
    const { writes, wrapper } = await mountPart(reloadOnSuccess)
    const base = request('refetch', outcome)
    const done = writes.run({ ...base, write: async () => {
      await gate
      await base.write()
    } })
    writes.invalidate()
    release()
    await done
    await flushPromises()
    expect(viewWriteRegistrySizes().locks).toBe(left)
    wrapper.unmount()
    expect(viewWriteRegistrySizes().locks).toBe(0)
  })

  it('前の印（値を持たない画面の書き換え）は、拒否の後も残る', async () => {
    const writes = await mountWrites(false)
    await run(writes, 'foreign', 'success')
    await run(writes, 'refetch', 'rejected')
    expect(writes.rewrittenElsewhere(member(42))).toBe(true)
  })

  it.each([
    ['refetch', false], ['write', false], ['foreign', false],
    ['refetch', true], ['write', true], ['foreign', true],
  ] as const)('%s（取り直す画面 %s）: 異なる ID で拒否を繰り返しても、ストアは増えない', async (hold, reloadOnSuccess) => {
    const writes = await mountWrites(reloadOnSuccess)
    for (const outcome of ['rejected', 'closureRejected', 'notSent'] as const) {
      for (let userId = 1; userId <= 5; userId++) await run(writes, hold, outcome, userId)
    }
    expect(viewWriteRegistrySizes()).toMatchObject({ locks: 0, writing: 0, unsettled: 0 })
  })
})
