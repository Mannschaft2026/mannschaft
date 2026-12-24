import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import AnalyticsPage from '~/pages/teams/[slug]/analytics.vue'
import AuditLogsPage from '~/pages/teams/[slug]/audit-logs.vue'
import VotingPage from '~/pages/teams/[slug]/voting.vue'
import ServiceRecordsPage from '~/pages/teams/[slug]/service-records.vue'
import GamificationPage from '~/pages/teams/[slug]/gamification.vue'
import PerformancePage from '~/pages/teams/[slug]/performance.vue'
import MemberInfoPage from '~/pages/teams/[slug]/member-info.vue'
import SchedulePage from '~/pages/teams/[slug]/schedule.vue'

/**
 * CMP-261125-1108 グループ1: チーム子ページの主 API が 403/404 のとき、
 * markIfDenied 経由で notFound を立て、エラートーストを出さない。500 は従来どおりトースト。
 */

const getAnalytics = vi.fn()
const listByTeam = vi.fn()
const getSessions = vi.fn()
const getRecords = vi.fn()
const getMyPoints = vi.fn()
const getMyBadges = vi.fn()
const getRankings = vi.fn()
const getTeamStats = vi.fn()
const getMyResponses = vi.fn()
const listSchedules = vi.fn()
const notifyError = vi.fn()

vi.mock('~/composables/useTeamShellContext', () => ({
  useTeamShellContext: () => ({ team: { value: null } }),
}))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 'x', numericId: 1 } }) }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-a' }, query: {}, path: '/teams/team-a/x' }))
mockNuxtImport('useAnalyticsApi', () => () => ({ getAnalytics }))
mockNuxtImport('useAuditLogApi', () => () => ({ listByTeam }))
mockNuxtImport('useVotingApi', () => () => ({ getSessions, createSession: vi.fn() }))
mockNuxtImport('useServiceRecordApi', () => () => ({ getRecords, createRecord: vi.fn() }))
mockNuxtImport('useGamificationApi', () => () => ({ getMyPoints, getMyBadges, getRankings }))
mockNuxtImport('usePerformanceApi', () => () => ({ getTeamStats }))
mockNuxtImport('useMemberInfoApi', () => () => ({ getMyResponses, upsertMyResponses: vi.fn() }))
mockNuxtImport('useScheduleApi', () => () => ({ listSchedules, getSchedule: vi.fn(), deleteSchedule: vi.fn() }))
mockNuxtImport('useRoleAccess', () => () => ({
  isAdmin: computed(() => false),
  isAdminOrDeputy: computed(() => false),
  roleName: computed(() => 'MEMBER'),
  can: () => false,
  canCreateVoteSession: computed(() => false),
  // 投票一覧（useVotingSessions）は loadPermissions の結果（{ ok }）を見て本文取得へ進む
  loadPermissions: vi.fn().mockResolvedValue({ ok: true }),
}))
mockNuxtImport('useNotification', () => () => ({
  success: vi.fn(),
  error: notifyError,
  showError: notifyError,
  warn: vi.fn(),
  info: vi.fn(),
}))

type ScopeNotFoundApi = { notFound: { value: boolean }, reset: () => void }
async function scopeNotFound(): Promise<ScopeNotFoundApi> {
  const mod = await import('~/composables/useScopeNotFound')
  return mod.useScopeNotFound() as unknown as ScopeNotFoundApi
}

afterEach(async () => {
  ;(await scopeNotFound()).reset()
})

async function flush() {
  for (let i = 0; i < 8; i++) await Promise.resolve()
  await nextTick()
}

// 初回マウント（ページ・PrimeVue の初回変換）は最初の case の 5 秒に収まらないことがあるため、hook 側で先に済ませる。
beforeAll(async () => {
  const warmup = await mountSuspended(AnalyticsPage)
  warmup.unmount()
})

beforeEach(() => {
  for (const m of [getAnalytics, listByTeam, getSessions, getRecords, getMyPoints, getMyBadges, getRankings, getTeamStats, getMyResponses, listSchedules, notifyError]) {
    m.mockReset()
  }
  getMyBadges.mockResolvedValue([])
  getRankings.mockResolvedValue([])
  getMyPoints.mockResolvedValue(null)
})

const err = (status: number) => ({ statusCode: status, response: { status } })

type Case = { name: string, page: object, fail: (status: number) => void, toastOn500: boolean }
const cases: Case[] = [
  { name: 'analytics', page: AnalyticsPage, fail: (s) => getAnalytics.mockRejectedValue(err(s)), toastOn500: true },
  { name: 'audit-logs', page: AuditLogsPage, fail: (s) => listByTeam.mockRejectedValue(err(s)), toastOn500: true },
  // 投票は useVotingSessions の handleApiError 経由。5xx のトーストは useApi の onResponseError が一元的に出す（CMP-261125-1951）ため、画面側では出さない
  { name: 'voting', page: VotingPage, fail: (s) => getSessions.mockRejectedValue(err(s)), toastOn500: false },
  { name: 'service-records', page: ServiceRecordsPage, fail: (s) => getRecords.mockRejectedValue(err(s)), toastOn500: true },
  { name: 'performance', page: PerformancePage, fail: (s) => getTeamStats.mockRejectedValue(err(s)), toastOn500: true },
  // gamification は 3 取得の認可が同一でない（ランキングだけ機能フラグも要する）ため、全取得の失敗で判定する
  {
    name: 'gamification',
    page: GamificationPage,
    fail: (s) => {
      getMyPoints.mockRejectedValue(err(s))
      getMyBadges.mockRejectedValue(err(s))
      getRankings.mockRejectedValue(err(s))
    },
    toastOn500: true,
  },
  { name: 'member-info', page: MemberInfoPage, fail: (s) => getMyResponses.mockRejectedValue(err(s)), toastOn500: true },
  // schedule は従来から一覧失敗でトーストを出さない（空表示）。notFound の立ち下がりのみ検証する
  { name: 'schedule', page: SchedulePage, fail: (s) => listSchedules.mockRejectedValue(err(s)), toastOn500: false },
]

describe('チーム子ページ グループ1 — 非所属・権限なし（CMP-261125-1108）', () => {
  for (const c of cases) {
    for (const status of [403, 404]) {
      it(`${c.name}: 主 API が ${status} なら notFound を立て、エラートーストを出さない`, async () => {
        c.fail(status)
        const wrapper = await mountSuspended(c.page)
        await flush()
        expect(notifyError).not.toHaveBeenCalled()
        expect((await scopeNotFound()).notFound.value).toBe(true)
        wrapper.unmount()
      })
    }

    it(`${c.name}: 主 API が 500 なら notFound は立てない${c.toastOn500 ? '（従来どおりトースト）' : ''}`, async () => {
      c.fail(500)
      const wrapper = await mountSuspended(c.page)
      await flush()
      if (c.toastOn500) expect(notifyError).toHaveBeenCalled()
      expect((await scopeNotFound()).notFound.value).toBe(false)
      wrapper.unmount()
    })
  }
})

describe('gamification — 一部の取得だけが 403/404（CMP-261125-1108）', () => {
  it('ランキングだけ 403（機能フラグ無効）なら notFound を立てず、取得できたポイントを表示する', async () => {
    getMyPoints.mockResolvedValue({ totalPoints: 1234, weeklyPoints: 8, monthlyPoints: 56, yearlyPoints: 789, badgeCount: 7 })
    getRankings.mockRejectedValue(err(403))
    const wrapper = await mountSuspended(GamificationPage)
    await flush()
    expect((await scopeNotFound()).notFound.value).toBe(false)
    expect(wrapper.text()).toContain('1,234')
    expect(notifyError).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('ポイントだけ 404 でも、他が成功していれば notFound を立てない', async () => {
    getMyPoints.mockRejectedValue(err(404))
    const wrapper = await mountSuspended(GamificationPage)
    await flush()
    expect((await scopeNotFound()).notFound.value).toBe(false)
    wrapper.unmount()
  })

  it('403 と 500 が混在するときは notFound を立てず、従来どおりトーストを出す', async () => {
    getMyPoints.mockRejectedValue(err(403))
    getMyBadges.mockRejectedValue(err(403))
    getRankings.mockRejectedValue(err(500))
    const wrapper = await mountSuspended(GamificationPage)
    await flush()
    expect((await scopeNotFound()).notFound.value).toBe(false)
    expect(notifyError).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })
})
