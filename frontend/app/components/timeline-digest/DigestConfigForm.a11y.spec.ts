// @vitest-environment happy-dom
/**
 * CMP-261230-2247 ダイジェスト設定の選択欄が、画面のラベル名で読み上げられること。
 *
 * PrimeVue Select の combobox は span なので label[for] だけでは名前が付かず、
 * 既定の aria-label（選択中の値）が名前になる。実物の Select を描画して aria-labelledby を検査する。
 */
import { describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import PrimeVue from 'primevue/config'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import DigestConfigForm from '~/components/timeline-digest/DigestConfigForm.vue'

const { getConfig } = vi.hoisted(() => ({ getConfig: vi.fn() }))
mockNuxtImport('useTimelineDigestApi', () => () => ({ getConfig, updateConfig: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ error: vi.fn(), success: vi.fn() }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

describe('CMP-261230-2247 自動生成設定の選択欄のラベル', () => {
  it('各コンボボックスの名前がラベル文言になり、label の for が本体を指す', async () => {
    getConfig.mockResolvedValue({
      data: {
        scheduleType: 'WEEKLY',
        scheduleTime: '09:00:00',
        scheduleDayOfWeek: 1,
        timezone: 'Asia/Tokyo',
        digestStyle: 'SUMMARY',
        autoTagIds: null,
        isEnabled: true,
      },
    })
    const wrapper = mount(DigestConfigForm, {
      props: { scopeType: 'TEAM', scopeId: 101 },
      global: {
        plugins: [PrimeVue],
        mocks: { $t: (key: string) => key },
        stubs: { PageLoading: true },
      },
      attachTo: document.body,
    })
    await flushPromises()

    const root = wrapper.element as HTMLElement
    const comboboxes = [...root.querySelectorAll<HTMLElement>('[role="combobox"]')]
    const names = comboboxes.map((box) =>
      document.getElementById(box.getAttribute('aria-labelledby') ?? '')?.textContent?.trim(),
    )
    expect(names).toEqual([
      'timeline_digest.label_schedule_type',
      'timeline_digest.label_day_of_week',
      'timeline_digest.label_timezone',
      'timeline_digest.label_digest_style',
    ])
    for (const box of comboboxes) {
      const label = root.querySelector(`label[for="${box.id}"]`)
      expect(label?.id).toBe(box.getAttribute('aria-labelledby'))
    }
    wrapper.unmount()
  })
})
