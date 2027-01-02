import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import ProjectRelatedTodoRow from '~/components/project/ProjectRelatedTodoRow.vue'

/**
 * サーバーの `yyyy-MM-dd` を、そのままではなく画面の言語の書き方で出す（CMP-260905-2214）。
 */
// 6言語の切り替えごとにロケールファイルを読み込むので、既定の 5 秒では足りないことがある
const SLOW = 60_000
const EXPECTED = {
  ja: '2026/04/05', en: '04/05/2026', zh: '2026/04/05', ko: '2026. 04. 05.', es: '05/04/2026', de: '05.04.2026',
} as const

/** 日付を言語の書き方にした画面。生の値に戻ったら落とす。 */
const FILES = [
  'components/activity/ActivityRecordList.vue',
  'components/circulation/CirculationList.vue',
  'components/dashboard/WidgetReturnStayPlan.vue',
  'components/effort/EffortStatsView.vue',
  'components/match-recruits/MatchRecruitDetailDialog.vue',
  'components/match-recruits/MatchRecruitList.vue',
  'components/payment/PaymentAdminPanel.vue',
  'components/project/ProjectMilestoneList.vue',
  'components/project/ProjectRelatedTodoRow.vue',
  'components/reservation/ReservationList.vue',
  'components/reservation/ReservationUnavailabilityManager.vue',
  'components/school/StudentTimelineCard.vue',
  'components/school/TeacherInboxNoticeList.vue',
  'components/shift-budget/AllocationFormModal.vue',
  'components/shift-budget/CorrectionLineList.vue',
  'components/timeline/TimelineEffortCard.vue',
  'components/villages/meetups/VillageMeetupDetailDialog.vue',
  'components/widgets/WidgetPersonalEffort.vue',
  'pages/action-memo/dashboard.vue',
  'pages/activities/[id].vue',
  'pages/activity/[id].vue',
  'pages/admin/ad-credit-limit-requests.vue',
  'pages/admin/ad-rate-cards.vue',
  'pages/admin/advertiser-accounts.vue',
  'pages/admin/organizations.vue',
  'pages/admin/shift-budget/close-corrections.vue',
  'pages/me/attendance/notices.vue',
  'pages/my/effort-records.vue',
  'pages/my/projects/[projectId].vue',
  'pages/my/projects/index.vue',
  'pages/my/reservations.vue',
  'pages/my/shifts.vue',
  'pages/organizations/[slug]/advertiser/credit-limit-requests.vue',
  'pages/organizations/[slug]/annual-plan.vue',
  'pages/organizations/[slug]/payment-requests/index.vue',
  'pages/organizations/[slug]/projects/[projectId].vue',
  'pages/organizations/[slug]/projects/index.vue',
  'pages/organizations/[slug]/tournaments/[tId]/index.vue',
  'pages/property-history/[id].vue',
  'pages/public/organizations/[slug]/index.vue',
  'pages/public/teams/[slug]/index.vue',
  'pages/reflections/recall.vue',
  'pages/reflections/themes/[themeId].vue',
  'pages/reflections/themes/index.vue',
  'pages/teams/[slug]/admin/matching.vue',
  'pages/teams/[slug]/advertiser/credit-limit-requests.vue',
  'pages/teams/[slug]/annual-plan.vue',
  'pages/teams/[slug]/effort-records.vue',
  'pages/teams/[slug]/payment-requests/[id].vue',
  'pages/teams/[slug]/payment-requests/index.vue',
  'pages/teams/[slug]/projects/[projectId].vue',
  'pages/teams/[slug]/projects/index.vue',
  'pages/teams/[slug]/service-records.vue',
  'pages/teams/[slug]/settings/hourly-rate.vue',
  'pages/villages/[id]/calendar.vue',
]
/** 表の列に値をそのまま出させる書き方（本文のスロットが無い列）。 */
const RAW_COLUMN = /<Column\b[^>]*\bfield="[\w.]*(?:Date|From|Until)"[^>]*\/>/g
const RAW = /\{\{\s*[\w.?]*\b(?:\w+Date|w\.date|\w+Until|effectiveFrom|date(?:From|To)|recordedOn|startOn|endOn|\w+(?:Starts|Ends)On|createdAt\?\.substring\(0, 10\))\s*(?:(?:\?\?|\|\|)[^}]*)?\}\}/g

describe('日付だけの値の表示', () => {
  afterEach(async () => { await useNuxtApp().$i18n.setLocale('en') })

  it('プロジェクトの関連タスクの期限が、6言語それぞれの書き方で出る', async () => {
    for (const [lang, date] of Object.entries(EXPECTED)) {
      await useNuxtApp().$i18n.setLocale(lang as keyof typeof EXPECTED)
      const w = await mountSuspended(ProjectRelatedTodoRow, {
        props: { todo: { id: 1, content: { title: 'T' }, status: 'OPEN', schedule: { dueDate: '2026-04-05' }, assignees: [] } as never },
      })
      expect(w.text(), lang).toContain(date)
      expect(w.text(), lang).not.toContain('2026-04-05')
    }
  }, SLOW)

  it('対象の画面が、日付の値をそのまま出していない', () => {
    const raw = FILES.flatMap((f) => {
      const source = readFileSync(resolve(process.cwd(), 'app', f), 'utf-8')
      return [...(source.match(RAW) ?? []), ...(source.match(RAW_COLUMN) ?? [])].map((hit) => `${f}: ${hit}`)
    })
    expect(raw).toEqual([])
  })
})
