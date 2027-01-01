import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'

const mocks = vi.hoisted(() => ({ history: vi.fn(), stats: vi.fn(), matchdays: vi.fn(), showError: vi.fn() }))
mockNuxtImport('useDatetime', () => () => ({ formatDateTime: (value: string) => `formatted:${value}` }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-a' }, query: {}, path: '/teams/team-a/tournaments' }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, locale: { value: 'ja' } }))
mockNuxtImport('useNotification', () => () => ({ showError: mocks.showError }))
mockNuxtImport('useTournamentApi', () => () => ({ getTeamTournamentHistory: mocks.history, getTeamTournamentStats: mocks.stats, getMatchdays: mocks.matchdays }))

const entry = (divisionId: number, participantId: number) => ({ organizationId: 3, identifiers: { tournamentId: 5, divisionId, participantId }, meta: { divisionName: `D${divisionId}` } })
const stubs = { PageHeader: true, PageLoading: true, DashboardEmptyState: true, SectionCard: { template: '<section><slot /></section>' } }
async function open() {
  const page = await import('~/pages/teams/[slug]/tournaments/index.vue')
  const wrapper = await mountSuspended(page.default, { global: { stubs, mocks: { $t: (key: string) => key } } })
  await flushPromises()
  return wrapper
}
const matchButton = (wrapper: Awaited<ReturnType<typeof open>>, index: number) => wrapper.findAll('button').filter(b => b.text() === 'tournament.roster.select_match')[index]!

beforeEach(() => { vi.resetAllMocks(); mocks.stats.mockResolvedValue({ data: null }) })
describe('参加大会からの導線', () => {
  it('主催組織IDを渡し、自チームの試合のみへのリンクを表示する', async () => {
    mocks.history.mockResolvedValue({ data: { history: [entry(11, 21)] } })
    mocks.matchdays.mockResolvedValue({ data: [{ name: '第1節', matches: [
      { id: 31, participants: { homeParticipantId: 21, awayParticipantId: 22 }, info: { scheduledDatetime: '2026-11-27T10:00:00Z' } },
      { id: 32, participants: { homeParticipantId: 22, awayParticipantId: 23 } },
      { id: 33, participants: { awayParticipantId: 21 } },
    ] }] })
    const wrapper = await open()
    expect(wrapper.find('a[href="/teams/team-a/tournaments/5/fees?orgId=3"]').exists()).toBe(true)
    expect(wrapper.find('a[href="/teams/team-a/tournaments/5/submissions?orgId=3"]').exists()).toBe(true)
    await matchButton(wrapper, 0).trigger('click'); await flushPromises()
    expect(mocks.matchdays).toHaveBeenCalledWith('3', 5, 11)
    expect(wrapper.find('a[href="/teams/team-a/tournaments/5/roster?matchId=31"]').text()).toContain('formatted:2026-11-27T10:00:00Z')
    expect(wrapper.find('a[href="/teams/team-a/tournaments/5/roster?matchId=33"]').exists()).toBe(true)
    expect(wrapper.find('a[href*="matchId=32"]').exists()).toBe(false)
    expect(wrapper.findAll('a a')).toHaveLength(0)
  })
  it('識別子欠落時は不正なリンクや試合取得を出さない', async () => {
    mocks.history.mockResolvedValue({ data: { history: [{ identifiers: { tournamentId: 5 } }] } })
    const wrapper = await open()
    expect(wrapper.find('a[href*="/fees"]').exists()).toBe(false)
    expect(wrapper.find('a[href*="/submissions"]').exists()).toBe(false)
    expect(wrapper.findAll('button').some(b => b.text() === 'tournament.roster.select_match')).toBe(false)
    expect(mocks.matchdays).not.toHaveBeenCalled()
  })
  it('取得拒否を空試合と区別し再試行できる', async () => {
    mocks.history.mockResolvedValue({ data: { history: [entry(11, 21)] } })
    mocks.matchdays.mockRejectedValueOnce(new Error('denied')).mockResolvedValueOnce({ data: [] })
    const wrapper = await open()
    await matchButton(wrapper, 0).trigger('click'); await flushPromises()
    expect(mocks.showError).toHaveBeenCalled()
    expect(wrapper.text()).not.toContain('tournament.roster.empty_match')
    await matchButton(wrapper, 0).trigger('click'); await flushPromises()
    expect(wrapper.text()).toContain('tournament.roster.empty_match')
  })
  it('別部門の遅い応答が他のカードを上書きしない', async () => {
    mocks.history.mockResolvedValue({ data: { history: [entry(11, 21), entry(12, 22)] } })
    let resolveFirst!: (value: unknown) => void
    mocks.matchdays.mockImplementationOnce(() => new Promise(resolve => { resolveFirst = resolve })).mockResolvedValueOnce({ data: [{ matches: [{ id: 42, participants: { homeParticipantId: 22 } }] }] })
    const wrapper = await open()
    await matchButton(wrapper, 0).trigger('click')
    await matchButton(wrapper, 1).trigger('click'); await flushPromises()
    resolveFirst({ data: [{ matches: [{ id: 41, participants: { homeParticipantId: 21 } }] }] }); await flushPromises()
    expect(wrapper.find('a[href*="matchId=41"]').exists()).toBe(true)
    expect(wrapper.find('a[href*="matchId=42"]').exists()).toBe(true)
  })
})
