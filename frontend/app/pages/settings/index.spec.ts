// @vitest-environment nuxt
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { setActivePinia } from 'pinia'
import { defineComponent, h } from 'vue'
import { createMemoryHistory, createRouter, RouterLink, useRouter as useInjectedRouter } from 'vue-router'
import { useNuxtApp, useState } from '#app'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import SettingsIndexPage from './index.vue'
import SettingsRanchSection from '~/components/settings/SettingsRanchSection.vue'
import { useAuthStore } from '~/stores/useAuthStore'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import { matchesExtendedScopeClosure, type ClosureState } from '~/constants/featureGates'

const external = vi.hoisted(() => ({ api: vi.fn() }))
mockNuxtImport('useApi', () => () => external.api)
// 公開フラグはアプリ全体の plugins/feature-flags.client.ts がログイン成立のたびに読み込む（CMP-261014-1425）。
// この画面の外部HTTP境界とは別系統なので、フラグ読取APIだけを差し替えて画面のHTTP計数に混ぜない。
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getPublicFlags: async () => [] }))

let originalLocale: string
beforeEach(async () => {
  const nuxt = useNuxtApp()
  setActivePinia(nuxt.$pinia)
  originalLocale = nuxt.$i18n.locale.value
  // 先行リリース A4-2: 既存の各ケースは範囲外が開いた状態で検証する（閉鎖中は専用の describe）
  useFeatureFlagStore().$patch({ closureState: 'open', flags: { FEATURE_BILLING_PAYMENT_ENABLED: true, FEATURE_PROMOTION_ENABLED: true } })
  const auth = useAuthStore()
  auth.$reset()
  auth.$patch({ user: {
    id: 1, email: 'synthetic@example.invalid', fullName: 'Synthetic',
    profileImageUrl: null, systemRole: 'MEMBER',
  } })
  await nuxt.runWithContext(() => {
    useState('settings-show-individual', () => false).value = false
    useState('settings-last-clicked', () => '').value = ''
  })
  external.api.mockReset()
  // 未参加・ウィジェット非表示の本人。入口の表示にこの取得を要求しない。
  external.api.mockResolvedValue({ data: {
    owner: null, dinosaur: null,
    widgets: [{ widgetKey: 'PERSONAL_DINOSAUR_RANCH', visible: false }],
  } })
})
afterEach(async () => {
  useAuthStore().$reset()
  await useNuxtApp().$i18n.setLocale(originalLocale as 'ja' | 'en' | 'zh' | 'ko' | 'es' | 'de')
  vi.restoreAllMocks()
})

describe('設定ハブの常時表示する本人牧場入口', () => {
  it.each(['ja', 'en'] as const)('%s: 個別設定を閉じた未参加本人にも既存訳の二リンクを表示する', async locale => {
    const i18n = useNuxtApp().$i18n
    await i18n.setLocale(locale)
    const wrapper = await mountSuspended(SettingsIndexPage)
    expect(wrapper.find('a[href="/settings/calendar-sync"]').exists()).toBe(false)
    const section = wrapper.getComponent(SettingsRanchSection)
    expect(section.get('h2').text()).toBe(i18n.t('ranch.title'))
    expect(section.get('a[href="/my/ranch"]').text()).toBe(i18n.t('ranch.settings.title'))
    expect(section.get('a[href="/my/ranch/results"]').text()).toBe(i18n.t('ranch.diagnosisResults.title'))
    expect(external.api).not.toHaveBeenCalled()
  })

  it.each(['/my/ranch', '/my/ranch/results'])('%s: 実NuxtLinkのクリックで本人routeへ遷移する', async target => {
    // 入口のリンク結線を実Vue Routerで検証する。Nuxtの認可middlewareは実機E2Eが担う。
    const destination = defineComponent({ render: () => null })
    const router = createRouter({
      history: createMemoryHistory(),
      routes: ['/settings', '/my/ranch', '/my/ranch/results'].map(path => ({
        path,
        component: destination,
      })),
    })
    await router.push('/settings')
    await router.isReady()
    let injectedRouter: ReturnType<typeof useInjectedRouter> | undefined
    const harness = defineComponent({
      setup() {
        injectedRouter = useInjectedRouter()
        return () => h(SettingsIndexPage)
      },
    })
    const wrapper = await mountSuspended(harness, {
      global: {
        plugins: [router],
        // test-utils既定RouterLinkはuseLink欠如時にクリックをno-opにする。
        // スタブではなくvue-router本体を登録し、実navigateを通す。
        components: { RouterLink },
      },
    })
    expect(injectedRouter).toBe(router)
    expect(router.currentRoute.value.path).toBe('/settings')

    await wrapper.get(`a[href="${target}"]`).trigger('click', { button: 0 })

    await vi.waitFor(() => expect(router.currentRoute.value.path).toBe(target), { timeout: 1000 })
    expect(external.api).not.toHaveBeenCalled()
  })
})

describe('設定ハブの範囲外項目（先行リリース A4-2・AC-1/2/4）', () => {
  const closedLinks = ['/my/ranch', '/my/ranch/results']
  // /settings/storage は陣 A4-7 T15（マスター裁可 2026-12-30「どちらも閉鎖中は隠す」）で範囲外ルートにした
  const closedHubItems = ['/settings/billing', '/settings/ad-preferences', '/settings/storage']

  async function mountWith(closure: ClosureState) {
    useFeatureFlagStore().$patch({ closureState: closure, flags: { FEATURE_BILLING_PAYMENT_ENABLED: true, FEATURE_PROMOTION_ENABLED: true } })
    const wrapper = await mountSuspended(SettingsIndexPage)
    // 個別設定の一覧は折りたたみなので、検索で全項目を並べて確かめる
    await wrapper.get('input').setValue('a')
    return wrapper
  }

  it.each<ClosureState>(['closed', 'unknown'])('閉鎖状態 %s では牧場入口と billing・広告の項目を出さない', async closure => {
    const wrapper = await mountWith(closure)
    for (const href of [...closedLinks, ...closedHubItems]) {
      expect(wrapper.find(`a[href="${href}"]`).exists(), href).toBe(false)
    }
    // 範囲内の項目は残る（全部消える退化を殺す対）
    expect(wrapper.find('a[href="/settings/account"]').exists()).toBe(true)
  })

  // 先行リリース A4-5 T4（AC-2e）: 連携ページの説明に LINE を出すのは範囲外が開いているときだけ
  it.each<ClosureState>(['closed', 'unknown'])('閉鎖状態 %s では連携の説明に LINE を出さない', async closure => {
    const wrapper = await mountWith(closure)
    const text = wrapper.get('a[href="/settings/linked-accounts"]').text()
    expect(text).not.toContain('LINE')
    expect(text).toContain('OAuth')
  })

  it('閉鎖が開なら連携の説明に LINE を出す', async () => {
    const wrapper = await mountWith('open')
    expect(wrapper.get('a[href="/settings/linked-accounts"]').text()).toContain('LINE')
  })

  // 先行リリース A4-5 T9（AC-3l）: 印鑑の一覧・再生成は範囲内へ編入した（マスター裁可 2026-12-17 Q1）ので、閉鎖中も出す
  it.each<ClosureState>(['closed', 'unknown', 'open'])('閉鎖状態 %s でも印鑑の項目（/settings/seals）を出す', async closure => {
    const wrapper = await mountWith(closure)
    expect(wrapper.find('a[href="/settings/seals"]').exists()).toBe(true)
  })

  it('ストレージの画面（/settings/storage）は閉鎖表に入っていて、直打ちも閉鎖表示になる（陣 A4-7 T15）', () => {
    expect(matchesExtendedScopeClosure('/settings/storage')).toBe(true)
    // 範囲内の設定は閉鎖表に入らない（全部閉じる退化を殺す対）
    expect(matchesExtendedScopeClosure('/settings/account')).toBe(false)
  })

  it('閉鎖が開なら従来どおり出す', async () => {
    const wrapper = await mountWith('open')
    for (const href of [...closedLinks, ...closedHubItems]) {
      expect(wrapper.find(`a[href="${href}"]`).exists(), href).toBe(true)
    }
  })
})
