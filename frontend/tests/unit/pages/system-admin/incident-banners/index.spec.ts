import { describe, it, expect, beforeAll, beforeEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import Button from 'primevue/button'
import DatePicker from 'primevue/datepicker'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'
import IncidentBannersPage from '~/pages/system-admin/incident-banners/index.vue'

/**
 * CMP-260922-2045 第2陣 G4 の根治テスト。
 *
 * `pages/system-admin/incident-banners/index.vue` はバナー一覧の取得失敗時に
 * トーストは出すものの、`banners` を空配列にリセットするだけで「登録された
 * バナーはありません」の空状態へ落ちていた。エラー専用状態（DashboardErrorState /
 * incident-banners-error-state）で修正した。検知候補（suggestions）は補助データで
 * 別セクション・折りたたみ式のため対象外。
 *
 * 検証観点:
 *   IB-001 取得失敗時に incident-banners-error-state が描画される
 *   IB-002（対照）取得成功・0件時はエラー状態を出さない
 */

const fetchList = vi.fn()
const fetchSuggestions = vi.fn()
const createBanner = vi.fn()

vi.mock('~/composables/useIncidentBannerAdmin', () => ({
  useIncidentBannerAdmin: () => ({
    fetchList,
    fetchSuggestions,
    createBanner,
    updateBanner: vi.fn(),
    publishBanner: vi.fn(),
    unpublishBanner: vi.fn(),
    deleteBanner: vi.fn(),
  }),
}))

const notificationMock = { success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }
vi.mock('~/composables/useNotification', () => ({ useNotification: () => notificationMock }))

mockNuxtImport('useAuthStore', () => () => ({ isSystemAdmin: true, loadFromStorage: () => {} }))

beforeAll(async () => {
  fetchList.mockResolvedValue({ data: [], meta: { total: 0 } })
  const warmup = await mountSuspended(IncidentBannersPage)
  warmup.unmount()
})

describe('pages/system-admin/incident-banners/index.vue — 取得失敗時のエラー状態', () => {
  beforeEach(() => {
    fetchList.mockReset()
    notificationMock.error.mockClear()
  })

  it('IB-001: 取得失敗時に incident-banners-error-state が描画される', async () => {
    fetchList.mockRejectedValue(new Error('network error'))
    const wrapper = await mountSuspended(IncidentBannersPage)
    await flushMicrotasks()

    expect(wrapper.find('[data-testid="incident-banners-error-state"]').exists()).toBe(true)
  })

  it('IB-002（対照）: 取得成功・0件時はエラー状態を出さない', async () => {
    fetchList.mockResolvedValue({ data: [], meta: { total: 0 } })
    const wrapper = await mountSuspended(IncidentBannersPage)
    await flushMicrotasks()

    expect(wrapper.find('[data-testid="incident-banners-error-state"]').exists()).toBe(false)
  })

  it('IB-003: 再試行は初回と同じ load() を呼ぶ', async () => {
    fetchList.mockRejectedValueOnce(new Error('network error'))
    fetchList.mockResolvedValueOnce({ data: [], meta: { total: 0 } })
    const wrapper = await mountSuspended(IncidentBannersPage)
    await flushMicrotasks()

    expect(wrapper.find('[data-testid="incident-banners-error-state"]').exists()).toBe(true)
    await wrapper.find('[data-testid="incident-banners-error-state-retry"]').trigger('click')
    await flushMicrotasks()

    expect(fetchList).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-testid="incident-banners-error-state"]').exists()).toBe(false)
  })
})

async function flushMicrotasks() {
  for (let i = 0; i < 5; i++) {
    await Promise.resolve()
  }
}

describe('CMP-260910-1557 インシデント掲示期間', () => {
  it('いずれかの日時が無効な間は掲示を登録せず、訂正後に1件だけ登録する', async () => {
    applyDatePickerManualInputFix(DatePicker)
    fetchList.mockResolvedValue({ data: [], meta: { total: 0 } })
    fetchSuggestions.mockResolvedValue({ data: [] })
    createBanner.mockResolvedValue({ data: { id: '1' } })
    const wrapper = await mountSuspended(IncidentBannersPage)
    try {
      const add = wrapper.findAllComponents(Button).find(button => button.props('icon') === 'pi pi-plus')
      expect(add).toBeDefined()
      await add!.trigger('click')
      const [start, end] = wrapper.findAllComponents(DatePicker)
      const input = end!.get('input')
      await start!.get('input').setValue('12/30/2030 11:00')
      await input.setValue('12/31/2030 11:00')
      await input.setValue('12/31/2030 11:')
      await input.trigger('blur')
      const message = input.element.closest('[role="dialog"]')?.querySelector('textarea')
      expect(message).not.toBeNull()
      message!.value = '合成掲示'
      message!.dispatchEvent(new Event('input', { bubbles: true }))
      await wrapper.vm.$nextTick()
      const dialog = input.element.closest('[role="dialog"]')!
      const save = [...dialog.querySelectorAll('button')].find(button => /^(保存|Save)$/.test(button.textContent?.trim() ?? ''))
      expect(dialog.querySelector('#incident-banner-end-error')?.getAttribute('role')).toBe('alert')
      expect(save).toBeDefined()
      expect(save!.disabled).toBe(true)
      expect(createBanner).not.toHaveBeenCalled()

      await input.setValue('12/31/2030 11:30')
      expect(save!.disabled).toBe(false)
      save!.click()
      await flushMicrotasks()
      expect(createBanner).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
        endsAt: new Date(2030, 11, 31, 11, 30).toISOString(),
      }))
    } finally {
      wrapper.unmount()
    }
  })
})
