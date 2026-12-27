/**
 * 陣 A4-7 T8a（CMP-261217-2355）: `run` の待機の失効。
 *
 * 不変条件: `run` の下で待つもの（照合・公開フラグや一覧の取り直し）は、すべてスコープ離脱・破棄で解除する。解除
 * された操作はロックと busy を後始末し、共有の進行（ページ内の排他・知らせ中）を切替先へ持ち越さない。遅れて届く
 * 結果は切替先に何も起こさない。例外は送った書き込みの応答で、届くまでは単一進行を保つ（save-race の spec）。
 */
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { defineComponent, h, nextTick, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import {
  providePageFlight,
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

/** 公開フラグの取り直し。テストが応答を握る。 */
const flags = vi.hoisted(() => ({ wait: null as Promise<void> | null }))
vi.mock('~/composables/useExtendedScopeView', async importOriginal => ({
  ...await importOriginal<typeof import('~/composables/useExtendedScopeView')>(),
  useExtendedScopeView: () => ({
    refreshClosure: () => flags.wait ?? Promise.resolve(),
    syncClosure: async () => {},
  }),
}))

function deferred<T = void>() {
  let resolvePromise!: (value: T) => void
  let reject!: (error: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolvePromise = res
    reject = rej
  })
  return { promise, resolve: resolvePromise, reject }
}

const scopeId = ref(1)
/** 一覧の取り直し。テストが応答を握る。 */
let listWait: Promise<ReloadResult> | null = null
const key = (scope: number) => viewTargetKeys.group({ type: 'team', id: scope }, 1)

type Writes = ReturnType<typeof useViewWriteOperations>
/** ページ内の進行を共有する 2 つの部品。`first` を破棄しても `second` は残る。 */
async function mountPage() {
  let first!: Writes
  let second!: Writes
  const showFirst = ref(true)
  const part = (assign: (writes: Writes) => void) => defineComponent({
    setup() {
      assign(useViewWriteOperations({
        reloading: () => false,
        reloadSince: () => listWait ?? Promise.resolve<ReloadResult>('applied'),
        scope: () => ({ type: 'team', id: scopeId.value }),
        reloadOnSuccess: true,
      }))
      return () => h('div')
    },
  })
  const First = part(writes => first = writes)
  const Second = part(writes => second = writes)
  const wrapper = await mountSuspended(defineComponent({
    setup() {
      providePageFlight()
      return () => h('div', [showFirst.value ? h(First) : null, h(Second)])
    },
  }))
  return { wrapper, first, second, showFirst }
}

async function settle() {
  await flushPromises()
  await nextTick()
  await flushPromises()
}

type Stage = 'verify' | 'write' | 'rejectedFlags' | 'notSentFlags' | 'successReload' | 'unknownReload'
const REJECTED = () => apiError(409, 'FEATURE_GATE_002')

/** 指定の段階で応答を待ったままになる操作。`release` で遅れて応答する。 */
function stalled(stage: Stage) {
  const gate = deferred<ReloadResult>()
  const callbacks = { success: vi.fn(), failure: vi.fn(), finish: vi.fn() }
  const request: ViewWriteRequest = {
    target: key(1),
    hold: 'refetch',
    effect: { kind: 'groupCreate', content: { name: 'g', targetRole: 'MEMBER', permissions: [], knownIds: null } },
    sendable: () => 'target',
    verify: stage === 'verify'
      ? async () => { await gate.promise }
      : stage === 'notSentFlags' ? async () => { throw REJECTED() } : undefined,
    write: async () => {
      if (stage === 'write') await gate.promise
      if (stage === 'rejectedFlags') throw REJECTED()
      if (stage === 'unknownReload') throw apiError(500, 'COMMON_999')
    },
    onSuccess: callbacks.success,
    onFailure: callbacks.failure,
    onFinish: callbacks.finish,
  }
  if (stage === 'rejectedFlags' || stage === 'notSentFlags') flags.wait = gate.promise.then(() => {})
  if (stage === 'successReload' || stage === 'unknownReload') listWait = gate.promise
  return {
    request,
    callbacks,
    release: () => gate.resolve('applied'),
  }
}

function nextRequest(scope: number) {
  const write = vi.fn(async () => {})
  const request: ViewWriteRequest = {
    target: viewTargetKeys.group({ type: 'team', id: scope }, 2),
    hold: 'write',
    effect: { kind: 'groupCreate', content: { name: 'g', targetRole: 'MEMBER', permissions: [], knownIds: null } },
    sendable: () => 'next',
    write,
    onSuccess: () => {},
    onFailure: () => {},
  }
  return { request, write }
}

beforeEach(() => {
  resetViewWriteLocks()
  warn.mockReset()
  scopeId.value = 1
  flags.wait = null
  listWait = null
})

const STAGES: Stage[] = ['verify', 'rejectedFlags', 'notSentFlags', 'successReload', 'unknownReload']

describe('run の下の待機は、スコープ離脱・破棄で解除する', () => {
  it.each(STAGES)('%s の応答待ちで別のスコープへ切り替えると、切替先ですぐ操作できる', async (stage) => {
    const { first } = await mountPage()
    const old = stalled(stage)
    let finished = false
    void first.run(old.request).then(() => { finished = true })
    await settle()

    scopeId.value = 2
    await settle()

    // 知らせ付きの取り直し（送らなかった場合）は、run の外で走る。
    expect(first.announcingReload()).toBe(false)
    if (stage !== 'notSentFlags') expect(finished).toBe(true)
    expect(first.isWriting(key(1))).toBe(false)
    flags.wait = null
    listWait = null
    const next = nextRequest(2)
    await first.run(next.request)
    expect(next.write).toHaveBeenCalledOnce()

    // 遅れて届く結果は、切替先に何も起こさない。
    warn.mockReset()
    old.callbacks.success.mockReset()
    old.callbacks.failure.mockReset()
    old.release()
    await settle()
    expect(old.callbacks.success).not.toHaveBeenCalled()
    expect(old.callbacks.failure).not.toHaveBeenCalled()
    expect(warn).not.toHaveBeenCalled()
    expect(first.notifiedReload()).toBe(false)
    expect(viewWriteRegistrySizes()).toMatchObject({ writing: 0, unsettled: 0 })
  })

  it.each(STAGES)('%s の応答待ちで部品を破棄すると、残る部品ですぐ操作できる', async (stage) => {
    const { first, second, showFirst } = await mountPage()
    const old = stalled(stage)
    let finished = false
    void first.run(old.request).then(() => { finished = true })
    await settle()

    showFirst.value = false
    await settle()

    if (stage !== 'notSentFlags') expect(finished).toBe(true)
    expect(first.announcingReload()).toBe(false)
    flags.wait = null
    listWait = null
    const next = nextRequest(1)
    await second.run(next.request)
    expect(next.write).toHaveBeenCalledOnce()
    old.release()
    await settle()
    expect(viewWriteRegistrySizes()).toMatchObject({ writing: 0, unsettled: 0 })
  })

  it('切り替えた後に拒否が届いた場合も、フラグの取り直しを待たずに元の対象のロックを解く', async () => {
    const { first } = await mountPage()
    const write = deferred()
    const callbacks = stalled('write')
    void first.run({ ...callbacks.request, write: () => write.promise })
    await settle()
    scopeId.value = 2
    await settle()
    flags.wait = new Promise<void>(() => {})
    write.reject(REJECTED())
    await settle()
    expect(first.isWriting(key(1))).toBe(false)
  })

  it.each(['切替', '破棄'] as const)('送った書き込みの応答待ちは、%sでも単一進行を保ち、届けば取り直しを待たずに解く', async (leave) => {
    const { first, second, showFirst } = await mountPage()
    const write = deferred()
    let finished = false
    void first.run({ ...stalled('successReload').request, write: () => write.promise }).then(() => { finished = true })
    await settle()
    if (leave === '切替') scopeId.value = 2
    else showFirst.value = false
    await settle()
    const next = leave === '切替' ? first : second
    const blocked = nextRequest(leave === '切替' ? 2 : 1)
    await next.run(blocked.request)
    expect(blocked.write).not.toHaveBeenCalled()
    expect(finished).toBe(false)

    write.resolve()
    await settle()
    expect(finished).toBe(true)
    const allowed = nextRequest(leave === '切替' ? 2 : 1)
    listWait = null
    await next.run(allowed.request)
    expect(allowed.write).toHaveBeenCalledOnce()
  })

  it('解除された操作の取り直しの完了は、切替先の進行中の書き込みを解かない', async () => {
    const { first } = await mountPage()
    const old = stalled('successReload')
    void first.run(old.request)
    await settle()
    scopeId.value = 2
    await settle()
    listWait = null
    const current = deferred()
    void first.run({ ...nextRequest(2).request, write: () => current.promise })
    await settle()

    old.release()
    await settle()

    const third = nextRequest(2)
    await first.run({ ...third.request, target: viewTargetKeys.group({ type: 'team', id: 2 }, 3) })
    expect(third.write).not.toHaveBeenCalled()
    expect(first.outcomeSettled()).toBe(false)
    current.resolve()
    await settle()
  })
})

describe('静的検査: run の下に、失効の仕組みがない待機を書かない', () => {
  const source = readFileSync(resolve(process.cwd(), 'app/composables/useViewWriteOperations.ts'), 'utf8')
  /** 宣言の行から、同じ字下げの閉じ括弧まで。 */
  function body(signature: string): string {
    const start = source.indexOf(signature)
    expect(start, signature).toBeGreaterThan(-1)
    const indent = source.slice(source.lastIndexOf('\n', start) + 1, start)
    const end = source.slice(start).search(new RegExp(`\\n${indent}\\},?\\n`))
    expect(end, signature).toBeGreaterThan(-1)
    return source.slice(start, start + end)
  }
  const awaited = (code: string) => code.split('\n')
    .filter(line => !/^\s*(\/\/|\/?\*)/.test(line))
    .flatMap(line => line.match(/\bawait\s+[\w.]+/g) ?? [])

  it('run が待つのは、失効付きの待ち口と、送った書き込みの応答だけ（その下の待機は、まとめて解除される）', () => {
    expect(awaited(body('async function run('))).toEqual(['await departure.until', 'await response'])
  })

  it('ロックを持ったままの後始末は、失効しない待機を持たない', () => {
    expect(awaited(body('async failed('))).toEqual([
      // 結果不明: 先にロックを解いてから待つ。
      'await unknownOutcome',
      'await departure.until',
      // DOM の反映だけで、通信を待たない。
      'await nextTick',
      // `scopeGeneration.until` を通す。
      'await refresh',
    ])
  })
})
