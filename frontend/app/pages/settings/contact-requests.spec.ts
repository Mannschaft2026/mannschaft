// @vitest-environment nuxt
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { useNuxtApp } from '#app'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import ContactRequestsPage from './contact-requests.vue'

mockNuxtImport('useContactApi', () => () => ({
  listReceivedRequests: async () => ({
    data: [
      {
        id: 1,
        requester: { fullName: 'Alice' },
        target: { fullName: 'Bob' },
        createdAt: '2026-01-01T00:00:00Z',
      },
    ],
  }),
  listSentRequests: async () => ({ data: [] }),
}))

const locales = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const

describe('連絡先申請の受信通知（CMP-261116-2056）', () => {
  let originalLocale: string
  beforeEach(() => {
    originalLocale = useNuxtApp().$i18n.locale.value
  })
  afterEach(async () => {
    await useNuxtApp().$i18n.setLocale(originalLocale as (typeof locales)[number])
  })

  it('配信済み通知の URL が認証付きの申請一覧に解決される', () => {
    const route = useNuxtApp().$router.resolve('/settings/contact-requests')

    expect(route.matched.at(-1)?.path).toBe('/settings/contact-requests')
    expect(route.meta.middleware).toBe('auth')
  })

  it.each(locales)('%s で受信した申請を最初に表示する', async (locale) => {
    const i18n = useNuxtApp().$i18n
    await i18n.setLocale(locale)

    const wrapper = await mountSuspended(ContactRequestsPage)
    await flushPromises()

    expect(i18n.te('contact_pages.requests.title', locale)).toBe(true)
    expect(wrapper.get('h1').text()).toBe(i18n.t('contact_pages.requests.title'))
    expect(wrapper.text()).toContain('Alice')
    expect(wrapper.text()).not.toContain('Bob')
  })
})
