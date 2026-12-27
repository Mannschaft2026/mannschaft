import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import SystemAdminIndexPage from '~/pages/system-admin/index.vue'

/**
 * システム管理ダッシュボードの文言（CMP-260905-2214）。
 * 実機の環境では用意しにくい申請・再審査の行、バッチの失敗・実行中、値の入った件数を、API をモックして確かめる。
 * 6言語の表示は実機 spec（cmp-260905-2214-system-admin-dashboard-i18n.real.spec.ts）で確かめる。
 */
const { api, dashboardApi, notice } = vi.hoisted(() => ({
  notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
  api: {
    getModerationDashboard: vi.fn(), getErrorReportStats: vi.fn(), getBatchLogs: vi.fn(),
    getWarningReReviews: vi.fn(), getUnflagRequests: vi.fn(),
  },
  dashboardApi: { getSystemDashboard: vi.fn() },
}))
mockNuxtImport('useSystemAdminApi', () => () => api)
mockNuxtImport('useAdminDashboardApi', () => () => dashboardApi)
mockNuxtImport('useNotification', () => () => notice)
// 起動プラグイン（extended-scope-closure）が実 API を呼ばないようにする
mockNuxtImport('useFeatureFlagsApi', () => () => ({
  getPublicFlags: () => Promise.resolve([]), getAnonymousFlags: () => Promise.resolve([]),
}))
mockNuxtImport('useRouteAvailability', () => () => ({ isRouteAvailable: () => true }))

const AT = '2026-12-01T00:00:00'
const batch = (id: number, status: string, processedCount = 0) => ({
  id, jobName: `job-${id}`, status, startedAt: AT, finishedAt: null, processedCount, errorMessage: null, createdAt: AT,
})
const pending = (id: number, userId: number) => ({ id, userId, reason: 'r', status: 'PENDING', createdAt: AT })

let wrapper: VueWrapper | undefined
async function mount() {
  wrapper = await mountSuspended(SystemAdminIndexPage, {
    global: { stubs: { SystemAdminSecurityScanCard: true, SystemAdminBatchSummary: true, SystemAdminQuickLinks: true } },
  })
  await flushPromises()
}
const text = () => wrapper!.text().replace(/\s+/g, ' ')

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
})
beforeEach(() => {
  vi.resetAllMocks()
  api.getModerationDashboard.mockResolvedValue({
    data: {
      pendingReportsCount: 1, pendingAppealsCount: 2, pendingReReviewsCount: 3, escalatedReReviewsCount: 4,
      pendingUnflagRequestsCount: 5, activeViolationsCount: 6, yabaiUsersCount: 7,
    },
  })
  api.getErrorReportStats.mockResolvedValue({
    data: {
      totalNew: 11, totalInvestigating: 12, totalReopened: 13, totalToday: 14,
      topErrors: [{ errorHash: 'h', errorMessage: 'boom', pageUrl: '/', occurrenceCount: 9, affectedUserCount: 1, lastOccurredAt: AT }],
    },
  })
  dashboardApi.getSystemDashboard.mockResolvedValue({ openFeedbacks: 15 })
  api.getBatchLogs.mockResolvedValue({ data: [batch(1, 'SUCCESS', 8), batch(2, 'FAILED'), batch(3, 'RUNNING')] })
  api.getWarningReReviews.mockResolvedValue({ data: [pending(1, 21)] })
  api.getUnflagRequests.mockResolvedValue({ data: [pending(2, 22)] })
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
})

describe('システム管理ダッシュボード', () => {
  // 表示言語の切替は毎回、その言語のファイル一式の読み込みを伴う。混んだ環境では既定の5秒を超えるため、上限を延ばす
  it('件数・一覧の文言を日本語で出し、表示言語の切替に追従する', async () => {
    await mount()
    expect(text()).toContain('システム管理ダッシュボード')
    expect(text()).toContain('プラットフォーム全体の状態を管理します')
    expect(text()).toMatch(/モデレーション状況 ?未対応通報 ?1 ?異議申立 ?2 ?再審査待ち ?3 ?エスカレーション ?4 ?フラグ解除申請 ?5 ?有効違反数 ?6 ?ヤバイユーザー ?7/)
    expect(text()).toMatch(/エラーレポート ?新規 ?11 ?調査中 ?12 ?再オープン ?13 ?今日の件数 ?14 ?頻出エラー TOP 1 ?boom ?9件/)
    expect(text()).toMatch(/目安箱 ?未対応の意見 ?15/)
    expect(text()).toMatch(/再審査待ち ?すべて表示 ?ユーザー #21.*フラグ解除申請 ?すべて表示 ?ユーザー #22/)
    expect(text()).toMatch(/バッチジョブ（直近） ?job-1 ?成功.*・8件処理.*job-2 ?失敗.*job-3 ?実行中/)
    const { $i18n } = useNuxtApp()
    try {
      await $i18n.setLocale('en')
      await flushPromises()
      expect(text()).toMatch(/Moderation status ?Open reports ?1 ?Appeals ?2 ?Awaiting re-review ?3 ?Escalations ?4 ?Flag removal requests ?5 ?Active violations ?6 ?High-risk users ?7/)
      expect(text()).toMatch(/Feedback ?Open feedback ?15/)
      expect(text()).toMatch(/job-1 ?Success.*・8 processed.*job-2 ?Failed.*job-3 ?Running/)
      expect(text()).toMatch(/View all ?User #21/)
    } finally {
      await $i18n.setLocale('ja')
    }
  }, 60_000)

  it('対応待ちとバッチの記録が無いときの文言を出す', async () => {
    api.getBatchLogs.mockResolvedValue({ data: [] })
    api.getWarningReReviews.mockResolvedValue({ data: [] })
    api.getUnflagRequests.mockResolvedValue({ data: [] })
    await mount()
    for (const message of ['対応待ちの再審査はありません', '対応待ちの申請はありません', 'バッチログがありません']) {
      expect(text()).toContain(message)
    }
  })

  it('応答を読み取れないときに失敗を知らせる', async () => {
    api.getUnflagRequests.mockResolvedValue({ data: {} })
    await mount()
    expect(notice.error).toHaveBeenLastCalledWith('データの取得に失敗しました')
  })
})
