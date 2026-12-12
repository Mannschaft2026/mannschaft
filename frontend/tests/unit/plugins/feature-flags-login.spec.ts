import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { effectScope, type EffectScope } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import featureFlagsPlugin from '~/plugins/feature-flags.client'
import { useAppNavGroups } from '~/composables/useAppNavGroups'
import { useAuthStore } from '~/stores/useAuthStore'
import { useNavSettingsStore } from '~/stores/useNavSettingsStore'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import type { NavFeatureItem } from '~/types/nav'

/**
 * CMP-261014-1425: 公開フラグはどのログイン経路でも読み込まれ、ゲート対象のナビ項目が出ること。
 *
 * ログイン画面・2FA・パスキー・OAuth はどれもリロードせず SPA のまま遷移する。起動時にしか
 * 読み込まないと、ログイン直後はフラグ未取得（= ゲート対象は非表示）のまま導線が消えていた。
 *
 * AC-1 SPA ログイン（未認証 → 認証済み）の直後に公開フラグが読み込まれ、フラグ ON のシフト導線が出る
 * AC-2 起動時に既に認証済みなら即時に読み込む（リロード経路）
 * AC-3 保護者同意待ちでは読み込まない（BE ゲートで塞がれるため）
 * AC-4 取得に失敗して未取得のままなら、次の画面遷移（page:finish）で取り直す
 * AC-5 ログアウト後に再ログインしたら読み直す
 */

const getPublicFlags = vi.fn()
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getPublicFlags }))

const SHIFT_ON = [{ flagKey: 'FEATURE_SHIFT_ENABLED', enabled: true }]

function navFeature(key: string, path: string): NavFeatureItem {
  return { key, labelKey: `nav.${key}`, icon: 'pi pi-clock', path, fixed: false, sortOrder: 10, mobileVisible: true, visible: true }
}

function navKeys(): string[] {
  return useAppNavGroups().groups.value.flatMap(g => g.items.map(i => i.key))
}

const scopes: EffectScope[] = []

/**
 * プラグインを実行する。nuxtApp.runWithContext だと Nuxt 側の pinia が inject され、テストで差し替えた
 * pinia と食い違うため、監視の寿命だけを持つ effectScope の中で実行する（各テスト後に停止）。
 */
function runPlugin(): void {
  const nuxtApp = useNuxtApp()
  const scope = effectScope()
  scopes.push(scope)
  scope.run(() => (featureFlagsPlugin as unknown as (app: typeof nuxtApp) => unknown)(nuxtApp))
}

function login(status = 'ACTIVE'): void {
  // @ts-expect-error テスト用に最小ユーザーstateを代入（ログイン成立 = user の確定）
  useAuthStore().user = { id: 1, systemRole: 'USER', status }
}

describe('公開フラグの読み込みとログイン経路', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    // シフト導線（/my/shift）は先行リリースの閉鎖表にも当たるため、閉鎖は開にして公開フラグの読み込みだけを検証する（A4-2）。
    useFeatureFlagStore().closureState = 'open'
    getPublicFlags.mockReset()
    getPublicFlags.mockResolvedValue(SHIFT_ON)
    useNavSettingsStore().features = [navFeature('my-shift', '/my/shift'), navFeature('todo', '/todos')]
  })

  afterEach(() => {
    scopes.splice(0).forEach(scope => scope.stop())
  })

  it('AC-1: SPA ログイン直後に公開フラグが読み込まれ、シフト導線が出る', async () => {
    runPlugin()
    await flushPromises()
    expect(getPublicFlags).not.toHaveBeenCalled()
    expect(navKeys()).not.toContain('my-shift')

    login()
    await flushPromises()

    expect(getPublicFlags).toHaveBeenCalledTimes(1)
    expect(useFeatureFlagStore().publicLoaded).toBe(true)
    expect(navKeys()).toContain('my-shift')
    expect(navKeys()).toContain('todo')
  })

  it('AC-2: 起動時に既に認証済みなら即時に読み込む', async () => {
    login()
    runPlugin()
    await flushPromises()

    expect(getPublicFlags).toHaveBeenCalledTimes(1)
    expect(navKeys()).toContain('my-shift')
  })

  it('AC-3: 保護者同意待ちでは読み込まない', async () => {
    runPlugin()
    login('PENDING_PARENTAL_CONSENT')
    await flushPromises()

    expect(useAuthStore().isPendingParentalConsent).toBe(true)
    expect(getPublicFlags).not.toHaveBeenCalled()
  })

  it('AC-4: 取得に失敗したら、次の画面遷移で取り直してナビに反映する', async () => {
    const consoleError = vi.spyOn(console, 'error').mockImplementation(() => {})
    getPublicFlags.mockRejectedValueOnce(new Error('503'))
    runPlugin()
    login()
    await flushPromises()

    expect(consoleError).toHaveBeenCalled()
    expect(useFeatureFlagStore().publicLoaded).toBe(false)
    expect(navKeys()).not.toContain('my-shift')

    await useNuxtApp().callHook('page:finish')
    await flushPromises()

    expect(getPublicFlags).toHaveBeenCalledTimes(2)
    expect(navKeys()).toContain('my-shift')
    consoleError.mockRestore()
  })

  it('AC-5: ログアウト後に再ログインしたら読み直す', async () => {
    runPlugin()
    login()
    await flushPromises()
    useAuthStore().user = null
    await flushPromises()
    login()
    await flushPromises()

    expect(getPublicFlags).toHaveBeenCalledTimes(2)
  })
})
