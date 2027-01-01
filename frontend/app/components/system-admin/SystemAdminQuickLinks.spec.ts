import { beforeEach, describe, expect, it } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { useNuxtApp } from '#imports'
import SystemAdminQuickLinks from './SystemAdminQuickLinks.vue'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import { GATE_ROUTE_MAP, type ClosureState } from '~/constants/featureGates'

// 公開フラグの外部取得は、導線の判定用storeを操作する本試験から分離する。
mockNuxtImport('useFeatureFlagsApi', () => () => ({
  getPublicFlags: async () => [],
  getAnonymousFlags: async () => [],
}))

describe('システム管理メニューの通常導線', () => {
  // 初回の翻訳辞書ロードは、導線そのものの描画検証から分離する。
  beforeEach(async () => {
    await useNuxtApp().$i18n.setLocale('ja')
  })

  it('閉鎖状態が未取得でも隔離イベント管理へ進める', async () => {
    setGates('unknown')
    const wrapper = await mountSuspended(SystemAdminQuickLinks)
    setGates('unknown')
    const links = wrapper.findAll('a[href="/system-admin/module-events"]')
    expect(links).toHaveLength(1)
    expect(links[0]!.text()).toBe('隔離イベント管理')
  })
  it('既存のメール送信管理タイトルからoutboxへ進める', async () => {
    const { $i18n } = useNuxtApp()
    const wrapper = await mountSuspended(SystemAdminQuickLinks)
    const links = wrapper.findAll('a[href="/system-admin/email-outbox"]')

    expect(links).toHaveLength(1)
    expect(links[0]!.text()).toBe($i18n.t('email_outbox.title'))
    expect(links[0]!.text()).toBe('メール送信キュー')
  })
})

/** 閉鎖状態と機能別キーを決める。offKeys に挙げたキーだけ OFF にする。 */
function setGates(closure: ClosureState, offKeys: string[] = []) {
  const store = useFeatureFlagStore()
  store.closureState = closure
  store.flags = Object.fromEntries(
    Object.keys(GATE_ROUTE_MAP).map((key) => [key, !offKeys.includes(key)]),
  )
}

describe('分析・ナビゲーション機能・村カテゴリへの導線（CMP-261225-0929）', () => {
  const ANALYTICS = '/system-admin/analytics'
  const NAV_FEATURES = '/system-admin/nav-features'
  const VILLAGE_CATEGORIES = '/system-admin/village-categories'

  beforeEach(() => setGates('unknown'))

  async function mountHrefs() {
    const wrapper = await mountSuspended(SystemAdminQuickLinks)
    return wrapper.findAll('a').map((a) => a.attributes('href'))
  }

  it.each([
    ['ja', 'ビジネス分析', 'ナビゲーション機能管理', '村カテゴリ管理'],
    ['en', 'Business analytics', 'Navigation feature management', 'Village Category Management'],
  ] as const)('%s: 公開中は3画面とも1つずつ、画面の見出しと同じ文言で出る', async (locale, analytics, navFeatures, villageCategories) => {
    setGates('open')
    const { $i18n } = useNuxtApp()
    await $i18n.setLocale(locale)
    try {
      const wrapper = await mountSuspended(SystemAdminQuickLinks)
      const texts = (to: string) => wrapper.findAll(`a[href="${to}"]`).map((a) => a.text())
      expect(texts(ANALYTICS)).toEqual([analytics])
      expect(texts(NAV_FEATURES)).toEqual([navFeatures])
      expect(texts(VILLAGE_CATEGORIES)).toEqual([villageCategories])
    } finally {
      await $i18n.setLocale('ja')
    }
  })

  it.each<ClosureState>(['closed', 'unknown'])('閉鎖状態 %s ではナビゲーション機能だけが出る', async (state) => {
    setGates(state)
    const hrefs = await mountHrefs()
    expect(hrefs).toContain(NAV_FEATURES)
    expect(hrefs).not.toContain(ANALYTICS)
    expect(hrefs).not.toContain(VILLAGE_CATEGORIES)
  })

  it('公開中でも分析の機能フラグが OFF なら分析だけ出ない', async () => {
    setGates('open', ['FEATURE_TRANSLATION_SEARCH_ENABLED'])
    const hrefs = await mountHrefs()
    expect(hrefs).not.toContain(ANALYTICS)
    expect(hrefs).toContain(NAV_FEATURES)
    expect(hrefs).toContain(VILLAGE_CATEGORIES)
  })
})
