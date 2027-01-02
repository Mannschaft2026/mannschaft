// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createI18n } from 'vue-i18n'
import TeamMatching from '~/pages/teams/[slug]/matching.vue'
import TeamTournaments from '~/pages/teams/[slug]/tournaments/index.vue'
import TeamFees from '~/pages/teams/[slug]/tournaments/[tId]/fees.vue'
import TeamTransfers from '~/pages/teams/[slug]/league-transfers.vue'
import OrgTournament from '~/pages/organizations/[slug]/tournaments/[tId]/index.vue'
import OrgRosters from '~/pages/organizations/[slug]/tournaments/[tId]/rosters.vue'
import OrgTransfers from '~/pages/organizations/[slug]/league-transfers/index.vue'
import MatchRequestList from '~/components/matching/MatchRequestList.vue'

/**
 * CMP-260905-2214: 大会・マッチング・リーグ移籍の7画面と募集一覧の部品を、本番の辞書（6言語）で描画して検証する。
 * 直書きの件数は番人 vue-no-hardcoded-japanese.spec.ts が見る。ここではキーの解決・値の埋め込みと順序・言語切替を見る。
 */
const api = vi.hoisted(() => ({
  createRequest: vi.fn(), searchRequests: vi.fn(), history: vi.fn(), stats: vi.fn(), listFees: vi.fn(), teamTransfers: vi.fn(),
  tournament: vi.fn(), divisions: vi.fn(), participants: vi.fn(), entrySummary: vi.fn(), rosters: vi.fn(),
  tournaments: vi.fn(), candidates: vi.fn(), inbound: vi.fn(),
}))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), info: vi.fn(), showError: vi.fn(), showSuccess: vi.fn() }))
const route = vi.hoisted(() => ({ params: { slug: 's', tId: '5' }, query: {} as Record<string, string>, path: '/' }))

mockNuxtImport('useRoute', () => () => route)
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useTeamAccessGate', () => () => ({
  state: ref('ok'), error: ref(null), load: vi.fn(), onOk: (fn: () => void) => fn(),
}))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: () => false }))
mockNuxtImport('useScopeNumericId', () => () => ({ resolveTeamNumericId: vi.fn().mockResolvedValue(5) }))
mockNuxtImport('useDatetime', () => () => ({ formatDate: (v: string) => v, formatDateTime: (v: string) => v }))
mockNuxtImport('useRelativeTime', () => () => ({ relativeTime: () => '-' }))
mockNuxtImport('useRoleAccess', () => () => ({ isAdminOrDeputy: ref(true), canManageScope: ref(true), roleResolved: ref(true), loadPermissions: vi.fn() }))
mockNuxtImport('useOrganizationApi', () => () => ({ getTeamsInOrg: vi.fn() }))
mockNuxtImport('useAuthStore', () => () => ({ user: { id: 1 } }))
mockNuxtImport('useMatchingApi', () => () => ({
  createRequest: api.createRequest, searchRequests: api.searchRequests, getTeamRequests: api.searchRequests,
  getPrefectures: async () => ({ data: [] }), getCities: async () => ({ data: [] }),
}))
mockNuxtImport('useTournamentApi', () => () => ({
  getTeamTournamentHistory: api.history, getTeamTournamentStats: api.stats,
  getTournament: api.tournament, getDivisions: api.divisions, getParticipants: api.participants, getEntrySummary: api.entrySummary,
}))
mockNuxtImport('useTournamentFee', () => () => ({ listFees: api.listFees, checkout: vi.fn() }))
mockNuxtImport('useMatchRoster', () => () => ({ getAllRosters: api.rosters, updateDeadline: vi.fn() }))
vi.mock('~/composables/tournament/useTeamLeagueTransfer', () => ({ useTeamLeagueTransfer: () => ({ getTeamTransfers: api.teamTransfers }) }))
vi.mock('~/composables/tournament/useLeagueTransfer', () => ({
  useLeagueTransfer: () => ({ getCandidates: api.candidates, getInboundTransfers: api.inbound }),
}))
vi.mock('~/composables/tournament/useTournamentBase', () => ({
  useTournamentBase: () => ({ getTournaments: api.tournaments, getDivisions: api.divisions }),
}))

type Tree = { [key: string]: string | Tree }
const locales = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
type Locale = typeof locales[number]
// import した辞書はビルド時にコンパイル済みの形になるため、JSON の原文を読む。
const read = (locale: Locale, name: string) =>
  JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${locale}/${name}.json`), 'utf8').replace(/^\uFEFF/, '')) as Tree
const messages = Object.fromEntries(locales.map(l => [l, { ...read(l, 'common'), ...read(l, 'matching'), ...read(l, 'tournament') }])) as Record<Locale, Tree>

/** 辞書の原文を引き、{名前} を値で埋める。無いキーはテストを落とす。 */
function text(locale: Locale, key: string, values: Record<string, string | number> = {}): string {
  const found = key.split('.').reduce<string | Tree | undefined>((node, part) => (typeof node === 'object' ? node[part] : undefined), messages[locale])
  if (typeof found !== 'string') throw new Error(`辞書に無いキー: ${locale} ${key}`)
  return Object.entries(values).reduce((s, [name, value]) => s.replace(`{${name}}`, String(value)), found)
}

const passthrough = defineComponent({
  inheritAttrs: false,
  setup: (_, { attrs, slots }) => () => h('div', {
    ...Object.fromEntries(['label', 'header', 'title', 'placeholder', 'message', 'data-testid'].filter(k => attrs[k]).map(k => [k.startsWith('data-') ? k : `data-${k}`, attrs[k]])),
    ...(Array.isArray(attrs.options) ? { 'data-options': JSON.stringify(attrs.options) } : {}),
    onClick: attrs.onClick,
  }, [slots.header?.(), slots.default?.(), slots.footer?.()]),
})
const table = defineComponent({
  props: { value: { type: Array, default: () => [] } },
  setup: (props, { slots }) => () => h('div', props.value.map(row => h('div', { 'data-row': '' }, (slots.default?.() ?? []).map(col => {
    const body = (col.children as { body?: (scope: { data: unknown }) => unknown } | null)?.body
    return h('span', {}, body ? [body({ data: row }) as never] : [])
  })))),
})

async function render(component: Parameters<typeof mount>[0], locale: Locale) {
  const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, missingWarn: false, messages: messages as never })
  const names = ['PageHeader', 'SectionCard', 'Button', 'Select', 'Column', 'Dialog', 'InputText', 'InputNumber', 'Textarea', 'DatePicker', 'Checkbox', 'Tabs', 'TabList', 'Tab', 'TabPanels', 'TabPanel', 'PageLoading', 'LoadingBounce', 'DashboardEmptyState', 'DashboardErrorState', 'NuxtLink', 'TeamAccessGate', 'BackButton', 'MatchRequestList', 'TournamentEntryModal', 'EntryMemberModal']
  const stubs = Object.fromEntries(names.map(n => [n, passthrough]))
  const wrapper = mount(component, { global: { plugins: [i18n], stubs: { ...stubs, DataTable: table } } })
  await flushPromises()
  return { wrapper, i18n }
}

/** 未解決のキーが残らず、日本語以外では仮名が出ないこと。 */
function expectTranslated(source: string, locale: Locale) {
  const html = source.replace(/<!--[\s\S]*?-->/g, '')
  expect(html).not.toMatch(/\b(?:matching|tournament|transfer|button|label|common)\.[a-z_]+/)
  if (locale !== 'ja') expect(html).not.toMatch(/[ぁ-んァ-ヶ]/)
}
const squash = (s: string) => s.replace(/\s+/g, ' ')

beforeEach(() => {
  vi.resetAllMocks()
  route.query = { orgId: '1' }
  api.searchRequests.mockResolvedValue({ data: [{ id: 1, status: { status: 'OPEN', proposalCount: 4 }, content: { title: 'T', activityType: 'EXCHANGE' }, participants: { level: 'BEGINNER' }, team: {} }] })
  api.history.mockResolvedValue({ data: { history: [{
    organizationSlug: 'o', identifiers: { tournamentId: 1 }, meta: { finalRank: 2, tournamentName: 'Cup', divisionName: 'D1', season: '2026' },
    record: { played: 11, wins: 6, draws: 3, losses: 2, points: 21 },
  }] } })
  api.stats.mockResolvedValue({ data: { totalTournaments: 7, totalPlayed: 40, totalWins: 21, totalDraws: 13, totalLosses: 6, totalScoreFor: 50, totalScoreAgainst: 32 } })
  api.listFees.mockResolvedValue([{ id: '1', title: 'F', amount: 100, paymentDue: '2020-01-01' }])
  const transfer = { id: 'x', teamId: 3, status: 'DISPATCHED', direction: 'PROMOTION', finalRank: 2, createdAt: '2026-01-01' }
  api.teamTransfers.mockResolvedValue({ data: [transfer] })
  api.inbound.mockResolvedValue({ data: [transfer] })
  api.tournaments.mockResolvedValue({ data: [] })
  api.tournament.mockResolvedValue({ data: { content: { name: 'Cup', format: 'GROUP_KNOCKOUT' }, structure: { status: 'OPEN' } } })
  api.divisions.mockResolvedValue({ data: [{ id: 5, name: 'D1' }] })
  api.participants.mockResolvedValue({ data: [{ id: 31, teamName: 'A' }, { id: 32, teamName: 'B' }] })
  api.entrySummary.mockResolvedValue({ data: { summary: [{ participantId: 31, entryCount: 7 }] } })
  api.rosters.mockResolvedValue([])
})

describe.each(locales)('大会・マッチング・リーグ移籍（%s）', (locale) => {
  it('マッチング: 作成ダイアログの入力欄と全選択肢', async () => {
    const { wrapper } = await render(TeamMatching, locale)
    expectTranslated(wrapper.html(), locale)
    const options = wrapper.findAll('[data-options]').map(w => JSON.parse(w.attributes('data-options')!) as { label: string, value: string }[])
    const expected = {
      category: ['ANY', 'ELEMENTARY', 'JUNIOR_HIGH', 'HIGH_SCHOOL', 'UNIVERSITY', 'ADULT', 'SENIOR'],
      activity_type: ['COMPETITION', 'PRACTICE', 'EXCHANGE', 'RECRUIT', 'OTHER'],
      level: ['ANY', 'BEGINNER', 'INTERMEDIATE', 'ADVANCED'],
      visibility: ['PLATFORM', 'ORGANIZATION'],
    }
    expect(options).toEqual(Object.entries(expected).map(([group, values]) =>
      values.map(value => ({ label: text(locale, `matching.${group}.${value}`), value }))))
    for (const key of ['title', 'category', 'activity_type', 'level', 'date_from', 'date_to', 'visibility', 'description'])
      expect(wrapper.text()).toContain(text(locale, `matching.form.${key}`))
    expect(wrapper.find(`[data-placeholder="${text(locale, 'matching.form.title_placeholder')}"]`).exists()).toBe(true)
  })

  it('募集一覧: 応募件数と取得失敗の通知', async () => {
    const { wrapper } = await render(MatchRequestList, locale)
    expectTranslated(wrapper.html(), locale)
    expect(wrapper.text()).toContain(text(locale, 'matching.list.proposal_count', { count: 4 }))
    for (const key of ['status.OPEN', 'activity_type.EXCHANGE', 'level.BEGINNER'])
      expect(wrapper.text()).toContain(text(locale, `matching.${key}`))
    api.searchRequests.mockRejectedValue(new Error('x'))
    await render(MatchRequestList, locale)
    expect(notify.showError).toHaveBeenCalledWith(text(locale, 'matching.list.load_failed'))
  })

  it('参加大会: 履歴の戦績が 試合・勝・分・敗 の順に出る', async () => {
    const { wrapper } = await render(TeamTournaments, locale)
    expectTranslated(wrapper.html(), locale)
    const p = 'tournament.team_page.'
    expect(wrapper.text()).toContain(text(locale, `${p}final_rank`, { rank: 2 }))
    expect(squash(wrapper.html().replace(/<[^>]+>/g, ' '))).toContain(squash([
      text(locale, `${p}record_played`, { count: 11 }), text(locale, `${p}record_wins`, { count: 6 }),
      text(locale, `${p}record_draws`, { count: 3 }), text(locale, `${p}record_losses`, { count: 2 }), text(locale, `${p}record_points`, { count: 21 }),
    ].join(' ')))
  })

  it('参加大会: 通算成績の値とランキングの案内', async () => {
    const { wrapper } = await render(TeamTournaments, locale)
    const p = 'tournament.team_page.'
    const tab = (key: string) => wrapper.findAll('button').find(b => b.text() === text(locale, p + key))!
    await tab('tab_stats').trigger('click')
    expectTranslated(wrapper.html(), locale)
    const pairs: [string, string, number][] = [
      ['tournament_count', 'stats_tournaments_value', 7], ['stats_played', 'stats_played_value', 40], ['wins', 'stats_wins_value', 21],
      ['draws', 'stats_draws_value', 13], ['losses', 'stats_losses_value', 6],
    ]
    const flat = squash(wrapper.html().replace(/<[^>]+>/g, ' '))
    for (const [label, value, count] of pairs)
      expect(flat).toContain(`${text(locale, p + label)} ${text(locale, p + value, { count })}`)
    expect(flat).toContain(text(locale, `${p}stats_score_diff`, { value: '+18' }))
    expect(flat).toContain(`${text(locale, `${p}stats_win_rate`)} 53%`)
    await tab('tab_ranking').trigger('click')
    expect(wrapper.html()).toContain(text(locale, `${p}ranking_empty`))
  })

  it('参加大会: 取得失敗の通知', async () => {
    api.history.mockRejectedValue(new Error('x'))
    await render(TeamTournaments, locale)
    expect(notify.showError).toHaveBeenCalledWith(text(locale, 'tournament.team_page.load_failed'))
  })

  it('参加費: 期限超過と組織ID未指定', async () => {
    const { wrapper } = await render(TeamFees, locale)
    expectTranslated(wrapper.html(), locale)
    expect(wrapper.text()).toContain(text(locale, 'tournament.fees.overdue'))
    route.query = {}
    await render(TeamFees, locale)
    expect(notify.error).toHaveBeenCalledWith(text(locale, 'tournament.fees.error_org_missing'))
  })

  it('リーグ移籍（チーム）: 順位・方向・状態', async () => {
    const { wrapper } = await render(TeamTransfers, locale)
    expectTranslated(wrapper.html(), locale)
    const p = 'tournament.transfer.'
    expect(wrapper.text()).toContain(`${text(locale, `${p}rank`)}: ${text(locale, `${p}rank_value`, { rank: 2 })}`)
    expect(wrapper.text()).toContain(text(locale, `${p}direction_promotion`))
    expect(wrapper.text()).toContain(text(locale, `${p}status_dispatched`))
  })

  it('リーグ移籍（組織）: 画面と確認ダイアログ', async () => {
    const { wrapper } = await render(OrgTransfers, locale)
    expectTranslated(wrapper.html(), locale)
    expect(wrapper.text()).toContain(text(locale, 'tournament.transfer.title'))
    expect(wrapper.text()).toContain(text(locale, 'tournament.transfer.target_org_id_hint'))
    expect(wrapper.text().split(text(locale, 'tournament.transfer.message_optional'))).toHaveLength(3)
    const inbound = wrapper.findAll('button').find(b => b.text().includes(text(locale, 'tournament.transfer.inbound')))!
    await inbound.trigger('click')
    expectTranslated(wrapper.html(), locale)
    for (const key of ['status_dispatched', 'direction_promotion', 'history_title', 'approve', 'decline'])
      expect(wrapper.html().replaceAll('&amp;', '&')).toContain(text(locale, `tournament.transfer.${key}`))
  })

  it('大会詳細: 状態・形式・エントリー人数（要約に無いチームは0）', async () => {
    const { wrapper } = await render(OrgTournament, locale)
    expectTranslated(wrapper.html(), locale)
    expect(wrapper.text()).toContain(text(locale, 'tournament.status.OPEN'))
    expect(wrapper.text()).toContain(text(locale, 'tournament.formats.GROUP_KNOCKOUT'))
    expect(wrapper.findAll('[data-row]').map(r => r.text())).toEqual([
      expect.stringContaining(text(locale, 'tournament.detail.entryCountValue', { count: 7 })),
      expect.stringContaining(text(locale, 'tournament.detail.entryCountValue', { count: 0 })),
    ])
    api.participants.mockRejectedValue(new Error('x'))
    await render(OrgTournament, locale)
    expect(notify.error).toHaveBeenCalledWith(text(locale, 'tournament.detail.participantsLoadError'))
  })

  it('メンバー表: 提出済みチーム数の単位', async () => {
    route.query = { matchId: '9' }
    api.rosters.mockResolvedValue([{ participantId: 1, teamId: 1, teamDisplayName: 'A', submitted: false, players: [], staff: [], entries: [] }])
    const { wrapper } = await render(OrgRosters, locale)
    expectTranslated(wrapper.html(), locale)
    expect(squash(wrapper.text()).replace('/ 1 ', '/ 1')).toContain(`/ 1${text(locale, 'tournament.roster.team_unit')}`)
  })
})

describe('大会・マッチングの共通のふるまい', () => {
  it('募集一覧の未知のコードはそのまま出す', async () => {
    api.searchRequests.mockResolvedValue({ data: [{ id: 1, status: { status: 'NEW_STATUS' }, content: { activityType: 'NEW_TYPE' }, participants: { level: 'NEW_LEVEL' }, team: {} }] })
    const { wrapper } = await render(MatchRequestList, 'en')
    for (const code of ['NEW_STATUS', 'NEW_TYPE', 'NEW_LEVEL']) expect(wrapper.text()).toContain(code)
  })

  it('未知の状態・形式はコードのまま出す', async () => {
    api.tournament.mockResolvedValue({ data: { content: { name: 'Cup', format: 'NEW_FORMAT' }, structure: { status: 'NEW_STATUS' } } })
    const { wrapper } = await render(OrgTournament, 'ja')
    expect(wrapper.text()).toContain('NEW_FORMAT')
    expect(wrapper.text()).toContain('NEW_STATUS')
    expect(wrapper.text()).not.toMatch(/tournament\.(?:status|formats)/)
  })

  it('表示中に言語を変えると選択肢も変わる', async () => {
    const { wrapper, i18n } = await render(TeamMatching, 'ja')
    expect(wrapper.html()).toContain(text('ja', 'matching.level.BEGINNER'))
    i18n.global.locale.value = 'de'
    await flushPromises()
    expect(wrapper.html()).toContain(text('de', 'matching.level.BEGINNER'))
    expect(wrapper.html()).not.toMatch(/[ぁ-んァ-ヶ]/)
  })
})
