import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import ScopeGuideContent from './ScopeGuideContent.vue'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import { GATE_ROUTE_MAP } from '~/constants/featureGates'

// 陣 A4-7 T5（CMP-261217-2355。AC-10）: 使い方と上限のガイドは、閉鎖中・未取得・取得失敗では
// 有料の札・有料の Q&A を出さず、範囲外の語を含む文言は `*_closed` に差し替える。
const h = vi.hoisted(() => ({ catalog: vi.fn(), storage: vi.fn(), anonymous: vi.fn().mockResolvedValue([]) }))
mockNuxtImport('useAdminDashboardApi', () => () => ({ getModuleCatalog: h.catalog }))
mockNuxtImport('useStorageUsageApi', () => () => ({ getMyStorageUsage: h.storage }))
mockNuxtImport('useFeatureFlagsApi', () => () => ({
  getPublicFlags: vi.fn().mockResolvedValue([]),
  getAnonymousFlags: h.anonymous,
}))

const PAID_TAG = '有料プランが必要'
const FORBIDDEN = /試合|ファイル|有料|プラン|料金|契約/

type State = 'closed' | 'unknown' | 'failed' | 'open'

async function setState(state: State) {
  const store = useFeatureFlagStore()
  if (state === 'failed') {
    // 強制再取得の失敗は unknown に戻る（実際の失敗経路を通す）
    store.closureState = 'open'
    h.anonymous.mockRejectedValueOnce(new Error('network'))
    await expect(store.refreshClosureState()).rejects.toThrow('network')
    expect(store.closureState).toBe('unknown')
    return
  }
  store.closureState = state
  // プラン一覧への導線は機能別キーも必要なので、ON に固定して閉鎖状態だけを振る
  store.flags = Object.fromEntries(Object.keys(GATE_ROUTE_MAP).map(key => [key, true]))
}

async function mountGuide(scopeType: 'team' | 'organization', withStorage: boolean) {
  h.storage.mockResolvedValue(
    withStorage
      ? [{
          scopeType: scopeType === 'team' ? 'TEAM' : 'ORGANIZATION', scopeId: 1, scopeName: 'x',
          slug: 'a', usedBytes: 80, fileCount: 1, includedBytes: 100, maxBytes: 100, usagePercent: 80,
        }]
      : [],
  )
  const wrapper = await mountSuspended(ScopeGuideContent, {
    props: { scopeType, slug: 'a' },
    global: {
      stubs: {
        PageHeader: { template: '<header><slot name="subtitle" /></header>' },
        SectionCard: { props: ['title'], template: '<section><h2>{{ title }}</h2><slot /></section>' },
        Tag: { props: ['value'], template: '<span class="tag">{{ value }}</span>' },
        NuxtLink: { props: ['to'], template: '<a :href="to"><slot /></a>' },
      },
    },
  })
  await flushPromises()
  return wrapper
}

let restoreLocale: () => Promise<void>
beforeAll(async () => {
  const { $i18n } = useNuxtApp()
  const initial = $i18n.locale.value
  restoreLocale = () => $i18n.setLocale(initial)
  await $i18n.setLocale('ja')
}, 60_000)
afterAll(() => restoreLocale())

beforeEach(() => {
  h.anonymous.mockReset().mockResolvedValue([])
  h.catalog.mockReset().mockResolvedValue({
    planLimit: 10,
    enabledCount: 1,
    modules: [{ moduleId: 1, name: '予定の機能', description: '説明', isEnabled: true, requiresPaidPlan: true }],
  })
  h.storage.mockReset()
})

describe('ScopeGuideContent の閉鎖（AC-10）', () => {
  it.each<[State, 'team' | 'organization', boolean]>([
    ['closed', 'team', true], ['closed', 'team', false], ['closed', 'organization', true],
    ['unknown', 'team', true], ['unknown', 'organization', false],
    ['failed', 'team', false], ['failed', 'organization', true],
  ])('%s の %s（容量の取得あり=%s）では有料の札・Q&A・範囲外の語が出ない', async (state, scope, withStorage) => {
    await setState(state)
    const wrapper = await mountGuide(scope, withStorage)
    expect(wrapper.find('[data-testid="scope-guide"]').exists()).toBe(true)
    const text = wrapper.text()
    expect(wrapper.findAll('.tag').map(tag => tag.text())).not.toContain(PAID_TAG)
    expect(text).not.toContain('有料になるのはどんなときですか')
    expect(wrapper.find('a[href^="/billing/plans"]').exists()).toBe(false)
    expect(text).not.toMatch(FORBIDDEN)
    // 容量の Q&A と導線は残す
    expect(text).toContain('ストレージの上限は？')
    expect(wrapper.find('a[href="/settings/storage"]').exists()).toBe(true)
    expect(text).toContain('機能数とストレージ')
    expect(text).toContain('新たに有効化できる選択式機能は最大 10 個です')
    if (!withStorage) expect(text).toContain('容量枠は管理設定によって変わります。')
    else expect(text).toContain('利用できる容量枠は')
  })

  it('閉鎖中は機能数の上限が取れないときも閉鎖用の文言にする', async () => {
    await setState('closed')
    h.catalog.mockResolvedValue({ modules: [] })
    const wrapper = await mountGuide('team', false)
    expect(wrapper.text()).toContain('時間をおいてもう一度確認してください')
    expect(wrapper.text()).not.toMatch(FORBIDDEN)
  })

  it('開放では従来どおり有料の札・Q&A・文言を出す', async () => {
    await setState('open')
    const wrapper = await mountGuide('team', false)
    const text = wrapper.text()
    expect(wrapper.findAll('.tag').map(tag => tag.text())).toContain(PAID_TAG)
    expect(text).toContain('有料になるのはどんなときですか')
    expect(wrapper.find('a[href^="/billing/plans"]').exists()).toBe(true)
    expect(text).toContain('機能数・料金・ストレージ')
    expect(text).toContain('予定、試合、タスク、資料')
    expect(text).toContain('予定・ファイル・投稿の操作')
    expect(text).toContain('容量枠は契約内容や管理設定によって変わります。')
  })

  it('閉鎖状態が後から開放に確定すると追従する', async () => {
    await setState('unknown')
    const wrapper = await mountGuide('team', false)
    expect(wrapper.text()).not.toContain('有料になるのはどんなときですか')
    useFeatureFlagStore().closureState = 'open'
    await flushPromises()
    expect(wrapper.text()).toContain('有料になるのはどんなときですか')
  })
})
