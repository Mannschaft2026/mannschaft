import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { createPinia, setActivePinia } from 'pinia'
import { useAuthStore } from '~/stores/useAuthStore'
import RecruitmentListingCard from './RecruitmentListingCard.vue'
import type { RecruitmentListingSummaryResponse } from '~/types/recruitment'

/**
 * 募集カードの日時整形（CMP-261005-2105 ②）。AC-1 / AC-3 / AC-4。
 */
type LocaleHolder = { locale: { value: string } }
const i18n = () => useNuxtApp().$i18n as unknown as LocaleHolder
let originalLocale = 'ja'

function setUserTimezone(timezone: string) {
  useAuthStore().user = { id: 1, email: 'u@example.com', fullName: 'U', profileImageUrl: null, timezone }
}

function listing(over: Partial<Record<'startAt' | 'endAt', unknown>> = {}): RecruitmentListingSummaryResponse {
  return {
    id: 1, title: 't', startAt: '2026-10-05T15:30:00Z', endAt: '2026-10-05T17:30:00Z', location: null,
    status: 'OPEN', participationType: 'INDIVIDUAL', capacity: 5, confirmedCount: 0, waitlistCount: 0,
    paymentEnabled: false, price: null, ...over,
  } as unknown as RecruitmentListingSummaryResponse
}

async function dateText(l: RecruitmentListingSummaryResponse) {
  const wrapper = await mountSuspended(RecruitmentListingCard, { props: { listing: l } })
  return wrapper.find('.pi-calendar').element.parentElement!.textContent!.replace(/\s+/g, ' ').trim()
}

beforeEach(() => {
  setActivePinia(createPinia())
  originalLocale = i18n().locale.value
  i18n().locale.value = 'ja'
})
afterEach(() => {
  i18n().locale.value = originalLocale
})

describe('RecruitmentListingCard 日時（CMP-261005-2105 ②）', () => {
  it('AC-1: 開始・終了が formatDateTime で出て ISO 文字列（T・秒・Z）が出ない', async () => {
    setUserTimezone('Asia/Tokyo')
    const text = await dateText(listing())
    expect(text).not.toMatch(/T\d{2}:|:\d{2}Z|Z\b/)
    expect(text).toContain('2026/10/06 00:30')
    expect(text).toContain('2026/10/06 02:30')
  })

  it('AC-4: ja + Asia/Tokyo で 2026-10-05T15:30:00Z は 2026/10/06 00:30', async () => {
    setUserTimezone('Asia/Tokyo')
    expect(await dateText(listing())).toContain('2026/10/06 00:30')
  })

  it('AC-4: 非 JST 利用者（America/New_York）は利用者 TZ で表示する', async () => {
    setUserTimezone('America/New_York')
    expect(await dateText(listing())).toContain('2026/10/05 11:30')
  })

  it('AC-3: null・空文字・不正文字列でも例外なく — を出し、片方欠損でも他方は表示する', async () => {
    setUserTimezone('Asia/Tokyo')
    for (const bad of [null, '', 'not-a-date', undefined]) {
      const onlyStart = await dateText(listing({ endAt: bad }))
      expect(onlyStart).toContain('2026/10/06 00:30')
      expect(onlyStart).toContain('—')
      const onlyEnd = await dateText(listing({ startAt: bad }))
      expect(onlyEnd).toContain('2026/10/06 02:30')
      expect(onlyEnd).toContain('—')
      const both = await dateText(listing({ startAt: bad, endAt: bad }))
      expect(both).toContain('—')
      expect(both).not.toContain('not-a-date')
    }
  })
})
