import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import DatePicker from 'primevue/datepicker'
import { beforeAll, describe, expect, it, vi } from 'vitest'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'
import WebhookApiKeyTab from './WebhookApiKeyTab.vue'

const { issueApiKey } = vi.hoisted(() => ({ issueApiKey: vi.fn() }))
mockNuxtImport('useWebhookApi', () => () => ({
  getApiKeys: async () => ({ data: [] }),
  issueApiKey,
}))

applyDatePickerManualInputFix(DatePicker)

describe('CMP-260910-1557 APIキーの有効期限', () => {
  beforeAll(async () => {
    await useNuxtApp().$i18n.setLocale('ja')
  })

  it('不完全な手入力で発行せず、明示的な消去では期限を送らない', async () => {
    issueApiKey.mockResolvedValue({ data: {} })
    const wrapper = await mountSuspended(WebhookApiKeyTab, {
      props: { scopeType: 'TEAM', scopeId: '42' },
      global: {
        stubs: {
          Dialog: {
            props: ['visible'],
            template: '<div v-if="visible" role="dialog"><slot /><slot name="footer" /></div>',
          },
        },
      },
    })
    try {
      const issue = wrapper.findAll('button').find(button => button.text() === '発行')
      expect(issue).toBeDefined()
      await issue!.trigger('click')
      await wrapper.get('input[placeholder="例: 外部連携システム"]').setValue('合成発行試験')
      const input = wrapper.getComponent(DatePicker).get('input')
      const future = new Date()
      future.setDate(future.getDate() + 4)
      const date = future.toLocaleDateString('sv-SE').replaceAll('-', '/')
      await input.setValue(date)
      await input.setValue(date.slice(0, -2))
      await input.trigger('blur')
      await wrapper.get('form').trigger('submit')
      await flushPromises()
      expect(issueApiKey).not.toHaveBeenCalled()
      expect(wrapper.find('#webhook-key-expiry-error').exists()).toBe(true)

      await input.setValue('')
      expect(wrapper.find('#webhook-key-expiry-error').exists()).toBe(false)
      await input.trigger('blur')
      await wrapper.get('form').trigger('submit')
      await vi.waitFor(() => expect(issueApiKey).toHaveBeenCalledOnce())
      expect(issueApiKey).toHaveBeenCalledWith(expect.objectContaining({ expiresAt: undefined }))
    } finally {
      wrapper.unmount()
    }
  })

  it('選べる最も早い日は、端末の時刻帯によらず日本の今日', async () => {
    // 日本では 12/29 の 1 時、UTC・米国ではまだ 12/28
    vi.useFakeTimers({ toFake: ['Date'], now: new Date('2026-12-28T16:00:00Z') })
    const wrapper = await mountSuspended(WebhookApiKeyTab, {
      props: { scopeType: 'TEAM', scopeId: '42' },
      global: { stubs: { Dialog: { props: ['visible'], template: '<div v-if="visible"><slot /></div>' } } },
    })
    try {
      await wrapper.findAll('button').find(button => button.text() === '発行')!.trigger('click')
      const minDate = wrapper.getComponent(DatePicker).props('minDate') as Date
      expect(toLocalDateString(minDate)).toBe('2026-12-29')
    } finally {
      wrapper.unmount()
      vi.useRealTimers()
    }
  })

  it('過去の日付を手入力したら、実在しない日付ではなく今日以降を求める', async () => {
    const wrapper = await mountSuspended(WebhookApiKeyTab, {
      props: { scopeType: 'TEAM', scopeId: '42' },
      global: { stubs: { Dialog: { props: ['visible'], template: '<div v-if="visible"><slot /></div>' } } },
    })
    try {
      await wrapper.findAll('button').find(button => button.text() === '発行')!.trigger('click')
      const input = wrapper.getComponent(DatePicker).get('input')
      await input.setValue('2020/01/01')
      expect(wrapper.get('#webhook-key-expiry-error').text()).toBe('有効期限には今日以降の日付を指定してください')
      await input.setValue('2027/13/45')
      expect(wrapper.get('#webhook-key-expiry-error').text()).toBe('実在する日付を入力してください。')
    } finally {
      wrapper.unmount()
    }
  })
})
