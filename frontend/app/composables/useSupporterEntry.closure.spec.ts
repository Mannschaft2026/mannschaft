// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { computed, defineComponent, h, nextTick, onBeforeUnmount, ref, shallowRef, toValue, watch } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import { useSupporterEntry } from './useSupporterEntry'
import { useFeatureFlagStore } from '~/stores/featureFlags'

/**
 * CMP-261010-1128 AC-1128-30 (d)・AC-1128-40（FE 試練）: 入口判定の composable は、閉鎖中に入口 API・状態取得を一切呼ばない。
 *
 * この spec は抽出スクリプト（docs/features/early_release/scripts/extract_screen_api_deps.py）の
 * `CLOSURE_GUARDED_SOURCES`（composables/useSupporterEntry.ts）・`CLOSURE_GUARDED_CALLS`（親ページへ名前で届く分）の
 * 除外理由として登録する spec（陣立て書 §1.4）。巡回 IT が新 GET を叩かないことの FE 側の根拠になる。
 *
 * 試練が定める契約:
 * - `useSupporterEntry({ scopeType, slug, verifyDetail? })`（scopeType: 'TEAM' | 'ORGANIZATION'、slug は MaybeRefOrGetter<string>）。
 *   戻り値に少なくとも `view`（Ref<'idle' | 'loading' | 'entry' | 'pendingCancel' | 'notFound' | 'error'>）・`load()`・
 *   `apply()`・`cancel()`・`refresh()` を持つ。setup で自動的に判定を始める。
 * - 閉鎖の判定は `useExtendedScopeOpen()`（featureFlags ストアの closureState が 'open' のときだけ開放）。
 *   閉鎖（'closed'）・未取得（'unknown'）・取得失敗（失敗後も 'unknown'）のどれでも、`useApi()` への要求を 1 回も出さない
 *   （入口 GET・状態 GET・詳細 GET・申請 POST・取消 DELETE のどれも）。'closed' の view は 'notFound'。
 * - 未取得のあいだは呼ばず、開放が確定したら 1 回だけ判定する。開放→閉鎖になったら取得済みの入口を捨てる。
 */

const mocks = vi.hoisted(() => ({
  api: vi.fn(),
  anonymousFlags: vi.fn(),
  auth: { isAuthenticated: true },
}))
vi.mock('~/composables/useApi', () => ({ useApi: () => mocks.api }))
vi.mock('~/composables/useFeatureFlagsApi', () => ({
  useFeatureFlagsApi: () => ({ getAnonymousFlags: mocks.anonymousFlags, getFlags: vi.fn(), getPublicFlags: vi.fn() }),
}))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }) }))
vi.mock('~/composables/useErrorHandler', () => ({ useErrorHandler: () => ({ handleApiError: vi.fn(), getFieldErrors: () => ({}) }) }))
vi.mock('~/stores/useAuthStore', () => ({ useAuthStore: () => mocks.auth }))
vi.stubGlobal('useApi', () => mocks.api)
vi.stubGlobal('useAuthStore', () => mocks.auth)
vi.stubGlobal('useNotification', () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
vi.stubGlobal('useErrorHandler', () => ({ handleApiError: vi.fn(), getFieldErrors: () => ({}) }))
vi.stubGlobal('useI18n', () => ({ t: (k: string) => k }))
vi.stubGlobal('ref', ref)
vi.stubGlobal('shallowRef', shallowRef)
vi.stubGlobal('computed', computed)
vi.stubGlobal('watch', watch)
vi.stubGlobal('toValue', toValue)
vi.stubGlobal('onBeforeUnmount', onBeforeUnmount)

type Entry = ReturnType<typeof useSupporterEntry>

function setup(scopeType: 'TEAM' | 'ORGANIZATION', verifyDetail = false): Entry {
  let out!: Entry
  mount(defineComponent({
    setup() {
      out = useSupporterEntry({ scopeType, slug: ref('secret'), verifyDetail })
      return () => h('div')
    },
  }))
  return out
}

/** 開放中なら入口カードになる応答（閉鎖が原因で呼ばれないことの対照に使う）。 */
function respondOpen() {
  mocks.api.mockImplementation(async (url: string) => {
    if (url.endsWith('/supporter-entry')) return { data: { scopeType: 'TEAM', name: 'Hidden', followStatus: 'NONE' } }
    if (url.endsWith('/follow/status')) return { data: { status: 'PENDING' } }
    throw Object.assign(new Error('HTTP 403'), { statusCode: 403, response: { status: 403 } })
  })
}

async function exerciseAll(e: Entry) {
  await e.load()
  await e.apply()
  await e.cancel()
  await e.refresh()
  await flushPromises()
}

beforeEach(() => {
  vi.clearAllMocks()
  setActivePinia(createPinia())
  mocks.auth.isAuthenticated = true
  respondOpen()
})

describe.each([
  ['TEAM', false],
  ['ORGANIZATION', false],
  ['ORGANIZATION', true],
] as const)('useSupporterEntry 閉鎖中の無呼び出し（%s・verifyDetail=%s）', (scopeType, verifyDetail) => {
  it('閉鎖中（closed）は入口・状態・詳細・申請・取消のどれも呼ばず、view は notFound', async () => {
    useFeatureFlagStore().closureState = 'closed'
    const e = setup(scopeType, verifyDetail)
    await flushPromises()
    await exerciseAll(e)

    expect(mocks.api).not.toHaveBeenCalled()
    expect(e.view.value).toBe('notFound')
  })

  it('閉鎖判定の未取得（unknown）のあいだは何も呼ばない', async () => {
    useFeatureFlagStore().closureState = 'unknown'
    const e = setup(scopeType, verifyDetail)
    await flushPromises()
    await exerciseAll(e)

    expect(mocks.api).not.toHaveBeenCalled()
    expect(e.view.value).not.toBe('entry')
    expect(e.view.value).not.toBe('pendingCancel')
  })

  it('閉鎖判定の取得失敗（失敗後も unknown）でも何も呼ばない', async () => {
    const store = useFeatureFlagStore()
    mocks.anonymousFlags.mockRejectedValue(new Error('network'))
    await expect(store.loadClosureState()).rejects.toThrow('network')
    expect(store.closureState).toBe('unknown')

    const e = setup(scopeType, verifyDetail)
    await flushPromises()
    await exerciseAll(e)

    expect(mocks.api).not.toHaveBeenCalled()
    expect(e.view.value).not.toBe('entry')
  })

  it('未取得のあいだは呼ばず、開放が確定したら判定を 1 回だけ行う（対照: 開放中は入口を呼ぶ）', async () => {
    const store = useFeatureFlagStore()
    store.closureState = 'unknown'
    const e = setup(scopeType, verifyDetail)
    await flushPromises()
    expect(mocks.api).not.toHaveBeenCalled()

    store.closureState = 'open'
    await nextTick()
    await flushPromises()
    const entryCalls = mocks.api.mock.calls.filter(c => String(c[0]).endsWith('/supporter-entry'))
    expect(entryCalls).toHaveLength(1)
    expect(e.view.value).toBe('entry')
  })
})

describe('開放→閉鎖', () => {
  it('開放中に取得した入口は、閉鎖になったら捨てて notFound にし、以後は呼ばない', async () => {
    const store = useFeatureFlagStore()
    store.closureState = 'open'
    const e = setup('TEAM')
    await flushPromises()
    expect(e.view.value).toBe('entry')
    const before = mocks.api.mock.calls.length

    store.closureState = 'closed'
    await nextTick()
    await flushPromises()
    expect(e.view.value).toBe('notFound')
    await exerciseAll(e)
    expect(mocks.api.mock.calls.length).toBe(before)
  })
})
