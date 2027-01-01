import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import ScopeGuideContent from './ScopeGuideContent.vue'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import { EXTENDED_SCOPE_FLAG_KEY } from '~/composables/useExtendedScope'
import { GATE_ROUTE_MAP } from '~/constants/featureGates'

// 陣 A4-7 T5（CMP-261217-2355。AC-10）: 使い方と上限のガイドは、閉鎖中・未取得・取得失敗では
// 有料の札・有料の Q&A を出さず、範囲外の語を含む文言は `*_closed` に差し替える。
// 陣 A4-7 T15（マスター裁可 2026-12-30「どちらも閉鎖中は隠す」）: 同じ条件で容量（ストレージ）の問い・導線・Q&A を出さず、
// 使用量 API も呼ばない。
const h = vi.hoisted(() => ({ catalog: vi.fn(), storage: vi.fn(), anonymous: vi.fn().mockResolvedValue([]) }))
mockNuxtImport('useAdminDashboardApi', () => () => ({ getModuleCatalogWithView: h.catalog }))
mockNuxtImport('useStorageUsageApi', () => () => ({ getMyStorageUsage: h.storage }))
mockNuxtImport('useFeatureFlagsApi', () => () => ({
  getPublicFlags: vi.fn().mockResolvedValue([]),
  getAnonymousFlags: h.anonymous,
}))

const PAID_TAG = '有料プランが必要'
const FORBIDDEN = /試合|ファイル|有料|プラン|料金|契約/
/** 容量（ストレージ）は範囲内の機能も使うが、閉鎖中のガイドでは触れない（陣 A4-7 T15。マスター裁可 2026-12-30）。 */
const STORAGE_WORDS = /ストレージ|容量/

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
    // 容量の問いと「使用量を確認」の導線は出さず、使用量 API も呼ばない（陣 A4-7 T15。マスター裁可 2026-12-30）
    expect(text).not.toContain('ストレージの上限は？')
    expect(wrapper.find('a[href="/settings/storage"]').exists()).toBe(false)
    expect(h.storage).not.toHaveBeenCalled()
    expect(text).not.toMatch(STORAGE_WORDS)
    // 選択式の機能の数の問いは残す
    expect(text).toContain('使える機能の数')
    expect(text).toContain('選択式の機能はいくつ使えますか？')
    expect(text).toContain('新たに有効化できる選択式機能は最大 10 個です')
  })

  it.each<State>(['closed', 'unknown', 'failed'])('%s の組織では容量の Q&A（チームとストレージ容量は共通ですか？）を出さない', async (state) => {
    await setState(state)
    const wrapper = await mountGuide('organization', true)
    const text = wrapper.text()
    expect(text).not.toContain('チームとストレージ容量は共通ですか？')
    expect(text).not.toMatch(STORAGE_WORDS)
    // ほかの Q&A は残る
    expect(text).toContain('組織の機能を有効にするのは誰ですか？')
    expect(text).toContain('メンバーの管理権限はどう決まりますか？')
    expect(h.storage).not.toHaveBeenCalled()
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
    // 開放中は容量の問いと導線を従来どおり出し、使用量を 1 回取る
    expect(text).toContain('ストレージの上限は？')
    expect(wrapper.find('a[href="/settings/storage"]').exists()).toBe(true)
    expect(h.storage).toHaveBeenCalledTimes(1)
  })

  it('開放中は取得した使用量を出し、組織では容量の Q&A も出す', async () => {
    await setState('open')
    h.anonymous.mockResolvedValue(publicFlag(true))
    h.catalog.mockResolvedValue(catalogResponse('OPEN'))
    const wrapper = await mountGuide('organization', true)
    const text = wrapper.text()
    expect(text).toContain('プランに含まれる容量は 100 B')
    expect(text).toContain('チームとストレージ容量は共通ですか？')
    expect(h.storage).toHaveBeenCalledTimes(1)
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

  it('未取得のあいだは使用量を取らず、開放に確定したら 1 回取って容量の問いを出す', async () => {
    await setState('unknown')
    const wrapper = await mountGuide('team', true)
    expect(h.storage).not.toHaveBeenCalled()
    expect(wrapper.text()).not.toContain('ストレージの上限は？')
    h.catalog.mockResolvedValue(catalogResponse('OPEN'))
    useFeatureFlagStore().closureState = 'open'
    await flushPromises()
    expect(h.storage).toHaveBeenCalledTimes(1)
    expect(wrapper.text()).toContain('ストレージの上限は？')
    expect(wrapper.text()).toContain('プランに含まれる容量は 100 B')
  })

  it('開放から閉鎖に変わったら容量の問いと取得済みの使用量を消す', async () => {
    await setState('open')
    h.anonymous.mockResolvedValue(publicFlag(true))
    h.catalog.mockResolvedValue(catalogResponse('OPEN'))
    const wrapper = await mountGuide('team', true)
    expect(wrapper.text()).toContain('プランに含まれる容量は 100 B')
    h.catalog.mockResolvedValue(catalogResponse('CLOSED'))
    useFeatureFlagStore().closureState = 'closed'
    await flushPromises()
    expect(wrapper.text()).not.toMatch(STORAGE_WORDS)
    expect(wrapper.find('a[href="/settings/storage"]').exists()).toBe(false)
    expect(h.storage).toHaveBeenCalledTimes(1)
  })

  it('閉鎖に変わる前に出した使用量の要求の応答が後から届いても、容量を出さない', async () => {
    await setState('open')
    h.anonymous.mockResolvedValue(publicFlag(true))
    h.catalog.mockResolvedValue(catalogResponse('OPEN'))
    let finish!: (value: unknown) => void
    h.storage.mockReturnValueOnce(new Promise((resolve) => { finish = resolve }))
    // 1 回目の要求だけ保留にする（mountGuide の既定の応答より先に使われる）
    const wrapper = await mountGuide('team', true)
    expect(h.storage).toHaveBeenCalledTimes(1)
    h.catalog.mockResolvedValue(catalogResponse('CLOSED'))
    useFeatureFlagStore().closureState = 'closed'
    await flushPromises()
    finish([{ scopeType: 'TEAM', scopeId: 1, scopeName: 'x', slug: 'a', usedBytes: 80, fileCount: 1, includedBytes: 100, maxBytes: 100, usagePercent: 80 }])
    await flushPromises()
    expect(wrapper.text()).not.toMatch(STORAGE_WORDS)
    wrapper.unmount()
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
    expect(text).toContain('使える機能の数')
    expect(text).not.toMatch(STORAGE_WORDS)
    expect(h.storage).not.toHaveBeenCalled()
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
