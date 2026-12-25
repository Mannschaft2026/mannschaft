import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import ScopeGuideContent from './ScopeGuideContent.vue'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import { EXTENDED_SCOPE_FLAG_KEY } from '~/composables/useExtendedScope'
import { GATE_ROUTE_MAP } from '~/constants/featureGates'

// 陣 A4-7 T5（CMP-261217-2355。AC-10）: 使い方と上限のガイドは、閉鎖中・未取得・取得失敗では
// 有料の札・有料の Q&A を出さず、範囲外の語を含む文言は `*_closed` に差し替える。
const h = vi.hoisted(() => ({ catalog: vi.fn(), storage: vi.fn(), anonymous: vi.fn().mockResolvedValue([]) }))
mockNuxtImport('useAdminDashboardApi', () => () => ({ getModuleCatalogWithView: h.catalog }))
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

const PAID_MODULE = { moduleId: 1, name: '予定の機能', description: '説明', isEnabled: true, requiresPaidPlan: true }

/** BE の応答。表示版は BE が範囲外を隠した時点の開閉（`CLOSED` なら絞り込み済み）。 */
function catalogResponse(view: 'OPEN' | 'CLOSED' | null, modules: object[] = [PAID_MODULE]) {
  return { data: { planLimit: 10, enabledCount: 1, modules }, view }
}

/** 公開フラグの応答。閉鎖状態の取り直し（表示版の食い違い）に使う。 */
function publicFlag(open: boolean) {
  return [{ flagKey: EXTENDED_SCOPE_FLAG_KEY, enabled: open }]
}

beforeEach(() => {
  h.anonymous.mockReset().mockResolvedValue([])
  h.catalog.mockReset().mockResolvedValue(catalogResponse('CLOSED'))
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
    h.catalog.mockResolvedValue({ data: { modules: [] }, view: 'CLOSED' })
    const wrapper = await mountGuide('team', false)
    expect(wrapper.text()).toContain('時間をおいてもう一度確認してください')
    expect(wrapper.text()).not.toMatch(FORBIDDEN)
  })

  it('開放では従来どおり有料の札・Q&A・文言を出す', async () => {
    await setState('open')
    h.anonymous.mockResolvedValue(publicFlag(true))
    h.catalog.mockResolvedValue(catalogResponse('OPEN'))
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
    h.catalog.mockResolvedValue(catalogResponse('OPEN'))
    useFeatureFlagStore().closureState = 'open'
    await flushPromises()
    expect(wrapper.text()).toContain('有料になるのはどんなときですか')
  })
})

// Codex 検分 P2-1: FE の閉鎖側（閉鎖・未取得・失敗）で BE が開放中だと、応答は範囲外の機能を含む全項目になる。
// 表示版が `CLOSED` でない応答の項目は描画しない。
describe('ScopeGuideContent の機能一覧と表示版（AC-10）', () => {
  const OUT_OF_SCOPE = [
    { moduleId: 11, slug: 'shift', name: 'シフト管理', description: 'シフトの作成と調整', isEnabled: true },
    { moduleId: 12, slug: 'payment', name: '決済管理', description: '会費の支払い', isEnabled: false },
    { moduleId: 13, slug: 'reservation', name: '予約管理', description: '施設の予約', isEnabled: false },
  ]
  const IN_SCOPE = { moduleId: 14, slug: 'todo', name: 'ToDo', description: '作業の管理', isEnabled: true }
  const OUT_WORDS = /シフト|決済|支払|予約/

  it.each<State>(['closed', 'unknown', 'failed'])(
    '%s で開放版の応答が届いても範囲外の機能の名前・説明を出さない', async (state) => {
      await setState(state)
      // 公開フラグの取り直しも失敗し続ける
      if (state !== 'closed') h.anonymous.mockRejectedValue(new Error('network'))
      else h.anonymous.mockResolvedValue(publicFlag(false))
      h.catalog.mockResolvedValue(catalogResponse('OPEN', [...OUT_OF_SCOPE, IN_SCOPE]))
      const wrapper = await mountGuide('team', false)
      expect(wrapper.text()).not.toMatch(OUT_WORDS)
      expect(wrapper.find('[data-testid="scope-guide-features-unavailable"]').exists()).toBe(true)
      // 「選択式機能はまだありません」と誤って案内しない
      expect(wrapper.text()).not.toContain('選択式機能はまだありません')
    })

  it('表示版が無い応答は、閉鎖中は描画しない', async () => {
    await setState('closed')
    h.catalog.mockResolvedValue(catalogResponse(null, OUT_OF_SCOPE))
    const wrapper = await mountGuide('team', false)
    expect(wrapper.text()).not.toMatch(OUT_WORDS)
  })

  it('閉鎖版の応答（BE が絞り込み済み）は、未取得でも項目を出す', async () => {
    await setState('unknown')
    h.anonymous.mockRejectedValue(new Error('network'))
    h.catalog.mockResolvedValue(catalogResponse('CLOSED', [IN_SCOPE]))
    const wrapper = await mountGuide('team', false)
    expect(wrapper.text()).toContain('作業の管理')
    expect(wrapper.find('[data-testid="scope-guide-features-unavailable"]').exists()).toBe(false)
  })

  it('食い違いは公開フラグを取り直し、開放と分かれば全項目を出す', async () => {
    await setState('unknown')
    h.anonymous.mockResolvedValue(publicFlag(true))
    h.catalog.mockResolvedValue(catalogResponse('OPEN', OUT_OF_SCOPE))
    const wrapper = await mountGuide('team', false)
    expect(useFeatureFlagStore().closureState).toBe('open')
    expect(wrapper.text()).toContain('シフトの作成と調整')
  })

  it('開放から閉鎖に変わったら範囲外の項目をすぐ消し、取り直す', async () => {
    await setState('open')
    h.anonymous.mockResolvedValue(publicFlag(true))
    h.catalog.mockResolvedValue(catalogResponse('OPEN', OUT_OF_SCOPE))
    const wrapper = await mountGuide('team', false)
    expect(wrapper.text()).toContain('シフトの作成と調整')
    h.catalog.mockResolvedValue(catalogResponse('CLOSED', [IN_SCOPE]))
    useFeatureFlagStore().closureState = 'closed'
    await flushPromises()
    expect(wrapper.text()).not.toMatch(OUT_WORDS)
    expect(wrapper.text()).toContain('作業の管理')
    expect(h.catalog).toHaveBeenCalledTimes(2)
  })
})

// Codex 検分 2 回目 P2: 公開フラグが開放のままサーバーが閉鎖すると、カタログは `CLOSED` で届く。
// 開放側の案内は、公開フラグと表示版の両方が開放のときだけ出す。
describe('ScopeGuideContent の案内の開放判定（AC-10）', () => {
  function expectClosedSide(wrapper: Awaited<ReturnType<typeof mountGuide>>) {
    const text = wrapper.text()
    expect(wrapper.findAll('.tag').map(tag => tag.text())).not.toContain(PAID_TAG)
    expect(text).not.toContain('有料になるのはどんなときですか')
    expect(wrapper.find('a[href^="/billing/plans"]').exists()).toBe(false)
    expect(text).not.toMatch(FORBIDDEN)
    expect(text).toContain('機能数とストレージ')
    expect(text).toContain('利用できる容量枠は')
    expect(text).toContain('チームでは日々の予定やタスクなど')
  }

  it('公開フラグが開放・カタログが閉鎖版で、取り直しが未完了の間は閉鎖側の案内にする', async () => {
    await setState('open')
    let finish!: () => void
    h.anonymous.mockReturnValue(new Promise((resolve) => { finish = () => resolve(publicFlag(false)) }))
    const wrapper = await mountGuide('team', true)
    expect(useFeatureFlagStore().closureState).toBe('open')
    expectClosedSide(wrapper)
    finish()
    await flushPromises()
    expect(useFeatureFlagStore().closureState).toBe('closed')
    expectClosedSide(wrapper)
    wrapper.unmount()
  })

  it('取り直しても公開フラグが開放のままなら、閉鎖版のカタログに合わせて閉鎖側を保つ', async () => {
    await setState('open')
    h.anonymous.mockResolvedValue(publicFlag(true))
    const wrapper = await mountGuide('team', true)
    expectClosedSide(wrapper)
    wrapper.unmount()
  })

  it('表示版の無い応答は、公開フラグが開放でも閉鎖側の案内にする', async () => {
    await setState('open')
    h.catalog.mockResolvedValue(catalogResponse(null))
    const wrapper = await mountGuide('team', true)
    expectClosedSide(wrapper)
    wrapper.unmount()
  })
})
