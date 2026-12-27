import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { useNuxtApp } from '#imports'
import SystemAdminDashboardPage from '~/pages/system-admin/index.vue'

/** 運営ダッシュボードの目安箱（運営宛て）の未対応件数（CMP-261225-1452）。 */
const { api, dashboardApi } = vi.hoisted(() => ({
  api: {
    getModerationDashboard: vi.fn(),
    getErrorReportStats: vi.fn(),
    getBatchLogs: vi.fn(),
    getWarningReReviews: vi.fn(),
    getUnflagRequests: vi.fn(),
  },
  dashboardApi: { getSystemDashboard: vi.fn() },
}))
mockNuxtImport('useSystemAdminApi', () => () => api)
mockNuxtImport('useAdminDashboardApi', () => () => dashboardApi)

const NORMAL = ['border-surface-300', 'bg-surface-0', 'dark:border-surface-600', 'dark:bg-surface-800']
const EMPHASIS = ['border-orange-200', 'bg-orange-50', 'dark:border-orange-800', 'dark:bg-orange-900/20']

let wrapper: VueWrapper | undefined
async function mount() {
  wrapper = await mountSuspended(SystemAdminDashboardPage, {
    global: {
      stubs: {
        SystemAdminSecurityScanCard: true,
        SystemAdminModerationKpi: true,
        SystemAdminErrorKpi: true,
        SystemAdminBatchSummary: true,
        SystemAdminQuickLinks: true,
        SystemAdminPendingPanel: true,
        SystemAdminBatchLogs: true,
      },
    },
  })
  await flushPromises()
}
const card = () => wrapper!.find('[data-testid="system-admin-feedback-kpi"]')
const count = () => wrapper!.find('[data-testid="system-admin-feedback-kpi-count"]').text()
const alerts = () => wrapper!.findAll('[role="alert"]').map((alert) => alert.text())

describe('運営ダッシュボード: 目安箱の未対応件数', () => {
  beforeEach(async () => {
    await useNuxtApp().$i18n.setLocale('ja')
    for (const fn of Object.values(api)) fn.mockReset().mockResolvedValue({ data: null })
    dashboardApi.getSystemDashboard.mockReset()
  })
  afterEach(() => {
    wrapper?.unmount()
    wrapper = undefined
    vi.restoreAllMocks()
  })

  it.each([
    { locale: 'ja', title: '目安箱', label: '未対応の意見' },
    { locale: 'en', title: 'Feedback', label: 'Open feedback' },
  ] as const)('$locale: 件数を出し、目安箱の一覧へ移れる', async ({ locale, title, label }) => {
    await useNuxtApp().$i18n.setLocale(locale)
    dashboardApi.getSystemDashboard.mockResolvedValue({ openFeedbacks: 7 })
    await mount()

    expect(count()).toBe('7')
    expect(card().text()).toContain(title)
    expect(card().text()).toContain(label)
    expect(card().findAll('a').map((a) => a.attributes('href'))).toEqual(['/system-admin/feedbacks'])
    expect(alerts()).toEqual([])
  })

  it('0 件は 0 と表示し、取得失敗の案内は出さない', async () => {
    dashboardApi.getSystemDashboard.mockResolvedValue({ openFeedbacks: 0 })
    await mount()

    expect(count()).toBe('0')
    expect(alerts()).toEqual([])
  })

  // 通常と強調の背景・枠を同時に付けると、CSS の並び順で通常側が勝って強調が見えない
  it.each([
    { openFeedbacks: 1, on: EMPHASIS, off: NORMAL },
    { openFeedbacks: 0, on: NORMAL, off: EMPHASIS },
  ])('$openFeedbacks 件: 背景・枠は通常と強調のどちらか一方だけを付ける', async ({ openFeedbacks, on, off }) => {
    dashboardApi.getSystemDashboard.mockResolvedValue({ openFeedbacks })
    await mount()

    const classes = card().find('a').classes()
    expect(classes).toEqual(expect.arrayContaining(on))
    expect(classes.filter((name) => off.includes(name))).toEqual([])
  })

  it('取得に失敗したら件数を出さず、取得失敗の案内を出す（他の項目は巻き込まない）', async () => {
    vi.spyOn(console, 'error').mockImplementation(() => {})
    dashboardApi.getSystemDashboard.mockRejectedValue(new Error('boom'))
    await mount()

    expect(card().exists()).toBe(false)
    expect(alerts()).toEqual([useNuxtApp().$i18n.t('error.section_load_failed')])
    expect(wrapper!.find('system-admin-moderation-kpi-stub').exists()).toBe(true)
  })
})
