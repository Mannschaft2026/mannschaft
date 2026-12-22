import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { useAuthStore } from '~/stores/useAuthStore'
import ListingDetailPage from './[id].vue'

/**
 * 募集詳細の日時整形（CMP-261005-2105 ②）。AC-2 / AC-3 / AC-4。
 */
const { getListing } = vi.hoisted(() => ({ getListing: vi.fn() }))
mockNuxtImport('useRecruitmentApi', () => () => ({
  getListing,
  listMyActiveParticipations: vi.fn().mockResolvedValue({ data: [] }),
  getDistributionTargets: vi.fn().mockResolvedValue({ data: [] }),
}))
mockNuxtImport('useNotification', () => () => ({ error: vi.fn(), success: vi.fn() }))
mockNuxtImport('useRoute', () => () => ({ params: { id: '1' }, path: '/recruitment-listings/1', query: {} }))

type LocaleHolder = { locale: { value: string } }
const i18n = () => useNuxtApp().$i18n as unknown as LocaleHolder
let originalLocale = 'ja'

function listing(over: Record<string, unknown> = {}) {
  return {
    id: 1, title: 'ttl', description: null, status: 'OPEN', participationType: 'INDIVIDUAL', scopeType: 'PERSONAL',
    startAt: '2026-10-05T15:30:00Z', endAt: '2026-10-05T17:30:00Z', applicationDeadline: '2026-10-04T15:30:00Z',
    capacity: 5, confirmedCount: 0, waitlistCount: 0, location: null, paymentEnabled: false, price: null,
    visibility: 'PUBLIC', createdBy: 999, ...over,
  }
}

async function fieldTexts(over: Record<string, unknown> = {}) {
  getListing.mockResolvedValue({ data: listing(over) })
  const wrapper = await mountSuspended(ListingDetailPage)
  await flushPromises()
  const grid = wrapper.find('.grid.grid-cols-2')
  const cells = grid.findAll(':scope > div')
  return cells.slice(0, 3).map(c => c.findAll('div')[1]!.text())
}

beforeEach(() => {
  useAuthStore().user = { id: 1, email: 'u@example.com', fullName: 'U', profileImageUrl: null, timezone: 'Asia/Tokyo' }
  originalLocale = i18n().locale.value
  i18n().locale.value = 'ja'
  getListing.mockReset()
})
afterEach(() => {
  i18n().locale.value = originalLocale
})

describe('募集詳細 日時（CMP-261005-2105 ②）', () => {
  it('AC-2/AC-4: startAt・endAt・applicationDeadline が利用者 TZ の formatDateTime で出る（ISO を出さない）', async () => {
    const [start, end, deadline] = await fieldTexts()
    expect(start).toBe('2026/10/06 00:30')
    expect(end).toBe('2026/10/06 02:30')
    expect(deadline).toBe('2026/10/05 00:30')
  })

  it('AC-4: America/New_York 利用者は自 TZ で表示する', async () => {
    useAuthStore().user = { id: 1, email: 'u@example.com', fullName: 'U', profileImageUrl: null, timezone: 'America/New_York' }
    const [start] = await fieldTexts()
    expect(start).toBe('2026/10/05 11:30')
  })

  it('AC-3: null・空文字・不正文字列は — を出し、他の欄は表示される', async () => {
    for (const bad of [null, '', 'not-a-date']) {
      const [start, end, deadline] = await fieldTexts({ startAt: bad, applicationDeadline: bad })
      expect(start).toBe('—')
      expect(end).toBe('2026/10/06 02:30')
      expect(deadline).toBe('—')
    }
  })

  it('AC-3: 終了日時だけ欠損でも開始日時・締切は表示し、終了は — を出す', async () => {
    for (const bad of [null, '', 'not-a-date']) {
      const [start, end, deadline] = await fieldTexts({ endAt: bad })
      expect(start).toBe('2026/10/06 00:30')
      expect(end).toBe('—')
      expect(deadline).toBe('2026/10/05 00:30')
    }
  })
})
