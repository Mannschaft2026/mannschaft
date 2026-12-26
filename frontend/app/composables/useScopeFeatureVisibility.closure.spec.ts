// @vitest-environment happy-dom
// S11（陣 A4-7 T8b。CMP-261217-2355）: 一般機能の表示設定は開閉に追従し、古い応答を捨て、保存に表示版を添える。
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, reactive, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useScopeFeatureVisibility } from './useScopeFeatureVisibility'
import { apiError, requireMatch, respond, type FakeRequest, type ServerView } from '../../tests/unit/helpers/extendedScopeApi'
import { createPinia, setActivePinia } from 'pinia'

const boundary = vi.hoisted(() => ({ api: vi.fn(), getAnonymousFlags: vi.fn() }))
vi.mock('~/composables/useApi', () => ({ useApi: () => boundary.api }))
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.getAnonymousFlags, getPublicFlags: vi.fn() }))
const shared = ref({})
// 進行中の要求の共有は app 単位。保留した要求を次のテストへ持ち越さないよう、テストごとに作り直す
const current = vi.hoisted(() => ({ app: {} }))
mockNuxtImport('useNuxtApp', () => () => current.app)
mockNuxtImport('useState', () => () => shared)
const auth = reactive({ user: { id: 'viewer-a' }, isAuthenticated: false, loadFromStorage: vi.fn() })
mockNuxtImport('useAuthStore', () => () => auth)

const server = { view: 'CLOSED' as ServerView, saved: 0 }
const features = () => (server.view === 'OPEN' ? ['chat', 'billing'] : ['chat'])
  .map(featureKey => ({ featureKey, memberVisible: true, supporterVisible: true }))
const gets = () => boundary.api.mock.calls.filter(([, o]) => (o as FakeRequest | undefined)?.method !== 'PUT')

function setup() {
  let policy!: ReturnType<typeof useScopeFeatureVisibility>
  const wrapper = mount(defineComponent({
    setup() {
      policy = useScopeFeatureVisibility('team', 'scope-a', 'MEMBER')
      return () => null
    },
  }))
  return { wrapper, get policy() { return policy } }
}
const keys = (p: ReturnType<typeof useScopeFeatureVisibility>) => p.features.value.map(f => f.featureKey)

describe('useScopeFeatureVisibility の開閉追従', () => {
  beforeEach(() => {
    // 表示版の追従で公開フラグのストアを読むため、pinia を用意する（CMP-261217-2355）
    setActivePinia(createPinia())
    shared.value = {}
    current.app = {}
    server.view = 'CLOSED'
    server.saved = 0
    boundary.api.mockReset().mockImplementation(async (_url: string, options?: FakeRequest) => {
      if (options?.method === 'PUT') {
        requireMatch(server.view, options)
        server.saved++
        return {}
      }
      return respond(server.view, options, { data: { features: features() } })
    })
    boundary.getAnonymousFlags.mockReset().mockImplementation(async () => [
      { flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: server.view === 'OPEN' },
    ])
    useFeatureFlagStore().closureState = 'closed'
  })

  it('公開フラグの開閉が変わったら、取り直して新しい一覧にする', async () => {
    const context = setup()
    await flushPromises()
    expect(keys(context.policy)).toEqual(['chat'])
    server.view = 'OPEN'
    useFeatureFlagStore().closureState = 'open'
    await flushPromises()
    expect(keys(context.policy)).toEqual(['chat', 'billing'])
    expect(gets()).toHaveLength(2)
    context.wrapper.unmount()
  })

  it('開閉が変わる前に始めた取得の応答は捨てる', async () => {
    let finishOld!: () => void
    boundary.api.mockImplementationOnce((_url: string, options?: FakeRequest) => new Promise((resolve) => {
      finishOld = () => resolve(respond('CLOSED', options, { data: { features: [] } }))
    }))
    const context = setup()
    await flushPromises()
    server.view = 'OPEN'
    useFeatureFlagStore().closureState = 'open'
    await flushPromises()
    finishOld()
    await flushPromises()
    expect(keys(context.policy)).toEqual(['chat', 'billing'])
    context.wrapper.unmount()
  })

  it.each(['取り直し成功', '取り直し失敗'])(
    '開始時 unknown の取得中に閉鎖が確定したら、遅れた OPEN は使わない（公開フラグの%s）', async (result) => {
      let finishOld!: () => void
      boundary.api.mockImplementationOnce((_url: string, options?: FakeRequest) => new Promise((resolve) => {
        finishOld = () => resolve(respond('OPEN', options, {
          data: { features: [{ featureKey: 'billing', memberVisible: true, supporterVisible: true }] },
        }))
      }))
      useFeatureFlagStore().closureState = 'unknown'
      const context = setup()
      await flushPromises()
      boundary.api.mockImplementationOnce(() => new Promise(() => {}))
      if (result === '取り直し失敗') boundary.getAnonymousFlags.mockRejectedValue(new Error('offline'))
      useFeatureFlagStore().closureState = 'closed'
      await flushPromises()
      finishOld()
      await flushPromises()
      expect(keys(context.policy)).toEqual([])
      context.wrapper.unmount()
    })

  it('公開フラグと食い違う応答は、公開フラグの取り直しに失敗しても使わない', async () => {
    let finishOld!: () => void
    boundary.api.mockImplementationOnce((_url: string, options?: FakeRequest) => new Promise((resolve) => {
      finishOld = () => resolve(respond('OPEN', options, {
        data: { features: [{ featureKey: 'billing', memberVisible: true, supporterVisible: true }] },
      }))
    }))
    const context = setup()
    await flushPromises()
    boundary.getAnonymousFlags.mockRejectedValue(new Error('offline'))
    finishOld()
    await flushPromises()
    expect(keys(context.policy)).toEqual(['chat'])
    context.wrapper.unmount()
  })

  it('応答の表示版と公開フラグが食い違ったら強制で取り直す（追加の GET は 1 回まで）', async () => {
    useFeatureFlagStore().closureState = 'open'
    const context = setup()
    await flushPromises()
    expect(boundary.getAnonymousFlags).toHaveBeenCalled()
    expect(useFeatureFlagStore().closureState).toBe('closed')
    expect(keys(context.policy)).toEqual(['chat'])
    expect(gets().length).toBeLessThanOrEqual(2)
    context.wrapper.unmount()
  })

  it('保存に取得時の表示版を添え、409 なら取り直して失敗を伝える', async () => {
    const context = setup()
    await flushPromises()
    await context.policy.save(features())
    expect(boundary.api.mock.calls.find(([, o]) => o?.method === 'PUT')![1].headers).toEqual({ 'X-Extended-Scope-View': 'CLOSED' })
    expect(server.saved).toBe(1)

    server.view = 'OPEN'
    await expect(context.policy.save(features())).rejects.toMatchObject({ data: { error: { code: 'FEATURE_GATE_002' } } })
    await flushPromises()
    expect(server.saved).toBe(1)
    expect(useFeatureFlagStore().closureState).toBe('open')
    expect(keys(context.policy)).toEqual(['chat', 'billing'])
    context.wrapper.unmount()
  })

  it('403 FEATURE_GATE_001 でも公開フラグを取り直す', async () => {
    const context = setup()
    await flushPromises()
    boundary.api.mockRejectedValueOnce(apiError(403, 'FEATURE_GATE_001'))
    await expect(context.policy.save(features())).rejects.toThrow('FEATURE_GATE_001')
    expect(boundary.getAnonymousFlags).toHaveBeenCalled()
    context.wrapper.unmount()
  })
})
