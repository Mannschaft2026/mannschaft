// CMP-261225-0240 検分指摘 4: 予約を管理できない人には BE が予約サマリの件数（pending_count / today_count）を省略する。
// 省略された件数を 0 と表示しない（0 件と「見る権限がない」を区別する）。試練。
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent } from 'vue'
import DashboardAdminReservationSummaryWidget from '~/components/dashboard/DashboardAdminReservationSummaryWidget.vue'

const mocks = vi.hoisted(() => ({ getAdminReservationSummary: vi.fn() }))
mockNuxtImport('useScopeTabApi', () => () => ({ getAdminReservationSummary: mocks.getAdminReservationSummary }))

class ImmediateObserver {
  constructor(private readonly cb: (entries: Array<{ isIntersecting: boolean }>) => void) {}
  observe() {
    this.cb([{ isIntersecting: true }])
  }
  disconnect() {}
  unobserve() {}
}

const stubs = {
  SectionCard: defineComponent({ props: ['title'], template: '<section><h2>{{ title }}</h2><slot /></section>' }),
  Message: defineComponent({ template: '<div data-testid="message"><slot /></div>' }),
  NuxtLink: defineComponent({ props: ['to'], template: '<a :href="String(to)" v-bind="$attrs"><slot /></a>' }),
}

async function mountWidget() {
  const wrapper = await mountSuspended(DashboardAdminReservationSummaryWidget, {
    props: { slug: 'fc' },
    global: { stubs },
  })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
  vi.stubGlobal('IntersectionObserver', ImmediateObserver)
})

describe('DashboardAdminReservationSummaryWidget（件数が省略されたとき）', () => {
  it('RSW-01: 件数が省略されたら件数の行を出さず、0 も表示しない。見る権限がない旨を出す', async () => {
    mocks.getAdminReservationSummary.mockResolvedValue({ pendingCount: undefined, todayCount: undefined })
    const wrapper = await mountWidget()

    expect(wrapper.find('[data-testid="admin-reservations-pending"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="admin-reservations-pending-count"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="admin-reservations-today"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('0')
    const notice = wrapper.find('[data-testid="admin-reservations-no-permission"]')
    expect(notice.exists()).toBe(true)
    expect(notice.text()).not.toBe('')
    expect(notice.text()).not.toContain('adminConsole.')
  })

  it('RSW-02: 件数があれば従来どおり表示する（0 件は 0 と表示する）', async () => {
    mocks.getAdminReservationSummary.mockResolvedValue({ pendingCount: 0, todayCount: 2 })
    const wrapper = await mountWidget()

    expect(wrapper.find('[data-testid="admin-reservations-pending"]').text()).toBe('0')
    expect(wrapper.find('[data-testid="admin-reservations-pending-count"]').text()).toBe('0')
    expect(wrapper.find('[data-testid="admin-reservations-today"]').text()).toBe('2')
    expect(wrapper.find('[data-testid="admin-reservations-no-permission"]').exists()).toBe(false)
  })
})
