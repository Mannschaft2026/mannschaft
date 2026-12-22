import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { ElectronicSeal } from '~/types/seal'

/**
 * 先行リリース A4-5 T9（CMP-261201-2347）: 電子印鑑の画面（/settings/seals）と account の印鑑節。
 *
 * マスター裁可（2026-12-17 Q1）で印鑑の一覧・再生成を範囲内へ編入した。スコープ別の既定と押印履歴は範囲外のまま
 * （マスター確定: 既定は閉鎖中は閉じたまま、押印履歴タブも閉鎖中は出さない）。
 *
 * AC-3l 閉鎖中（未取得・失敗を含む）はプレビューと再生成だけ。既定・履歴タブとガイドの該当カードが無く、
 *       GET scope-defaults・GET stamps は 0 件。開放中は 3 タブがそろい、各 1 回取得する
 * AC-3m 一覧と既定は独立に取得する（開放中に既定だけ失敗しても一覧は表示される）
 * AC-1k 未取得→開放の確定で既定を 1 回だけ取得する
 */
const mocks = vi.hoisted(() => ({
  getSeals: vi.fn(),
  getScopeDefaults: vi.fn(),
  getStampLogs: vi.fn(),
  regenerateSeals: vi.fn(),
  updateScopeDefaults: vi.fn(),
  error: vi.fn(),
  success: vi.fn(),
}))
const scopeOpen = ref(false)

mockNuxtImport('useSealApi', () => () => ({
  getSeals: mocks.getSeals,
  getScopeDefaults: mocks.getScopeDefaults,
  getStampLogs: mocks.getStampLogs,
  regenerateSeals: mocks.regenerateSeals,
  updateScopeDefaults: mocks.updateScopeDefaults,
}))
mockNuxtImport('useNotification', () => () => ({ error: mocks.error, success: mocks.success }))
mockNuxtImport('useExtendedScopeOpen', () => () => scopeOpen)
mockNuxtImport('useAuthStore', () => () => ({ user: { id: 7 }, currentUser: { id: 7 } }))

const SealsPage = (await import('~/pages/settings/seals.vue')).default
const SettingsSealSection = (await import('~/components/settings/SettingsSealSection.vue')).default
const SealGuideContent = (await import('~/components/seal/SealGuideContent.vue')).default

const SEAL: ElectronicSeal = { sealId: 1, variant: 'LAST_NAME', displayText: '山田', svgData: '<svg/>', createdAt: '', updatedAt: '' }

const TAB_PREVIEW = '[data-testid="seal-tab-preview"]'
const TAB_DEFAULTS = '[data-testid="seal-tab-defaults"]'
const TAB_HISTORY = '[data-testid="seal-tab-history"]'

beforeEach(() => {
  vi.clearAllMocks()
  scopeOpen.value = false
  mocks.getSeals.mockResolvedValue([SEAL])
  mocks.getScopeDefaults.mockResolvedValue([])
  mocks.getStampLogs.mockResolvedValue({ data: [], meta: { nextCursor: null } })
})

describe('/settings/seals（A4-5 T9）', () => {
  it('AC-3l 閉鎖中はプレビュー（一覧・再生成）だけで、既定・履歴は描かず呼ばない', async () => {
    const wrapper = await mountSuspended(SealsPage)
    await flushPromises()

    expect(wrapper.find(TAB_PREVIEW).exists()).toBe(true)
    expect(wrapper.find(TAB_DEFAULTS).exists()).toBe(false)
    expect(wrapper.find(TAB_HISTORY).exists()).toBe(false)
    expect(wrapper.find('[data-testid="seal-regenerate"]').exists()).toBe(true)
    expect(mocks.getSeals).toHaveBeenCalledTimes(1)
    expect(mocks.getScopeDefaults).not.toHaveBeenCalled()
    expect(mocks.getStampLogs).not.toHaveBeenCalled()
    expect(mocks.error).not.toHaveBeenCalled()
  })

  it('AC-3l 開放中は 3 タブがそろい、一覧・既定・履歴を各 1 回取得する', async () => {
    scopeOpen.value = true
    const wrapper = await mountSuspended(SealsPage)
    await flushPromises()

    expect(wrapper.find(TAB_PREVIEW).exists()).toBe(true)
    expect(wrapper.find(TAB_DEFAULTS).exists()).toBe(true)
    expect(wrapper.find(TAB_HISTORY).exists()).toBe(true)
    expect(mocks.getSeals).toHaveBeenCalledTimes(1)
    expect(mocks.getScopeDefaults).toHaveBeenCalledTimes(1)
    expect(mocks.getStampLogs).toHaveBeenCalledTimes(1)
  })

  it('AC-3m 開放中に既定だけ失敗しても一覧は表示され、通知は既定の失敗の 1 件だけ', async () => {
    scopeOpen.value = true
    mocks.getScopeDefaults.mockRejectedValue(new Error('403'))
    const wrapper = await mountSuspended(SealsPage)
    await flushPromises()

    expect(wrapper.html()).toContain('山田')
    expect(mocks.error).toHaveBeenCalledTimes(1)
  })

  it('AC-1k 未取得→開放の確定で既定を 1 回だけ取得する', async () => {
    await mountSuspended(SealsPage)
    await flushPromises()
    expect(mocks.getScopeDefaults).not.toHaveBeenCalled()

    scopeOpen.value = true
    await flushPromises()
    expect(mocks.getScopeDefaults).toHaveBeenCalledTimes(1)
  })
})

describe('account の印鑑節 SettingsSealSection（A4-5 T9）', () => {
  function mountSection() {
    return mountSuspended(SettingsSealSection, {
      props: { seals: [SEAL], scopeDefaults: [], regeneratingSeals: false, sealActiveTab: '0', userId: 7 },
    })
  }

  it('AC-3l 閉鎖中はプレビューと再生成だけで、既定・履歴タブは描かず押印履歴を呼ばない', async () => {
    const wrapper = await mountSection()
    await flushPromises()

    expect(wrapper.find(TAB_PREVIEW).exists()).toBe(true)
    expect(wrapper.find(TAB_DEFAULTS).exists()).toBe(false)
    expect(wrapper.find(TAB_HISTORY).exists()).toBe(false)
    expect(mocks.getStampLogs).not.toHaveBeenCalled()
  })

  it('AC-3l 開放中は 3 タブがそろう', async () => {
    scopeOpen.value = true
    const wrapper = await mountSection()
    await flushPromises()

    expect(wrapper.find(TAB_DEFAULTS).exists()).toBe(true)
    expect(wrapper.find(TAB_HISTORY).exists()).toBe(true)
  })
})

describe('印鑑のガイド SealGuideContent（A4-5 T9）', () => {
  it('AC-3l 閉鎖中はデフォルト設定・押印履歴のカードを出さない', async () => {
    const wrapper = await mountSuspended(SealGuideContent)
    expect(wrapper.find('[data-testid="seal-guide-preview"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="seal-guide-regenerate"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="seal-guide-defaults"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="seal-guide-history"]').exists()).toBe(false)
  })

  it('開放中は 4 枚のカードを出す', async () => {
    scopeOpen.value = true
    const wrapper = await mountSuspended(SealGuideContent)
    expect(wrapper.find('[data-testid="seal-guide-defaults"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="seal-guide-history"]').exists()).toBe(true)
  })
})
