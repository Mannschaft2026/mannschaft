import { describe, it, expect, beforeAll, beforeEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { ref } from 'vue'
import RosterPage from '~/pages/teams/[slug]/tournaments/[tId]/roster.vue'
import RostersPage from '~/pages/organizations/[slug]/tournaments/[tId]/rosters.vue'

/**
 * CMP-261201-2239: 試合メンバー表の「選手を追加」は userId=0 の行を積むだけで、選択 UI も氏名列も無かった。
 * 候補 API（rosters/me/candidates）から選ぶ形に直し、userId=0 の行を作らない。
 *
 *   PS-001 選手追加は候補から選び、userId=0 の行を作らない
 *   PS-002 氏名列に displayName が出る
 *   PS-003 選択済みは候補から除外され、行削除で候補へ戻る
 *   PS-004 候補取得失敗で handleApiError が呼ばれ、追加できない
 *   PS-005 一般メンバーは候補 API を呼ばない
 *   PS-006 不明行（userId<=0 / 氏名なし）は目印付きで表示され、削除できる
 *   PS-007 テンプレ適用後も uniformSetId を保持し、スキップ件数があれば通知する
 *   PS-008 提出失敗は TOUR_021 / 063 / 064 で固有の文言を出す（テンプレ適用の失敗も同様）
 *   PS-009 isStarter は null を送らず、未指定は false。displayName は送らない
 *   PS-010 締切後（locked）は候補 API を呼ばない
 *   PS-011 主催者画面は表示名 null のとき「不明なユーザー」を表示する
 */

const state = vi.hoisted(() => ({ query: {} as Record<string, string>, isAdmin: true }))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
const api = vi.fn()
const handleApiError = vi.fn()
const getEntryTemplates = vi.fn()
const resolveContext = vi.fn()

mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-slug', tId: '7' }, query: state.query }))
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useTournamentApi', () => () => ({ getEntryTemplates }))
mockNuxtImport('useMatchOrgContext', () => () => ({ resolveContext }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError }))
mockNuxtImport('useRoleAccess', () => () => ({ isAdminOrDeputy: ref(state.isAdmin), loadPermissions: vi.fn(async () => {}) }))
mockNuxtImport('useNotification', () => () => notify)

const ROSTER_URL = '/api/v1/tournaments/7/matches/5/rosters/me'
const CANDIDATES_URL = `${ROSTER_URL}/candidates`

const candidates = [
  { userId: 42, displayName: '選手A' },
  { userId: 43, displayName: '選手B' },
  { userId: 44, displayName: '選手C' },
]

function rosterBody(overrides: Record<string, unknown> = {}) {
  return {
    data: {
      matchId: 5,
      participantId: 1,
      teamId: 22,
      locked: false,
      rosterDeadline: null,
      skippedPlayerCount: 0,
      players: [
        {
          id: 1,
          userId: 42,
          displayName: '選手A',
          isStarter: null,
          jerseyNumber: 10,
          position: null,
          registrationNumber: null,
          uniformSetId: null,
        },
      ],
      staff: [],
      ...overrides,
    },
  }
}

let rosterResponse = rosterBody()

function routeApi(url: string) {
  if (url === CANDIDATES_URL) return Promise.resolve({ data: candidates })
  return Promise.resolve(rosterResponse)
}

interface PlayerRow {
  userId: number
  displayName?: string | null
  isStarter?: boolean | null
  uniformSetId?: string | null
}
interface RosterPageVm {
  playerRows: PlayerRow[]
  candidates: Array<{ userId: number; displayName: string }>
  availableCandidates: Array<{ userId: number; displayName: string }>
  candidatesError: boolean
  canAddPlayer: boolean
  selectedTemplateId: string | null
  addPlayerFromCandidate: (userId: number) => void
  removePlayer: (index: number) => void
  isUnknownRow: (row: PlayerRow) => boolean
  hasUnknownRows: boolean
  applyTemplate: () => Promise<void>
  submitRoster: () => Promise<void>
}

async function settle() {
  for (let i = 0; i < 6; i++) await new Promise((r) => setTimeout(r, 0))
}

async function mountPage() {
  const wrapper = await mountSuspended(RosterPage)
  await settle()
  return { wrapper, vm: wrapper.vm as unknown as RosterPageVm }
}

function candidateCalls() {
  return api.mock.calls.filter((c) => c[0] === CANDIDATES_URL)
}

beforeAll(async () => {
  resolveContext.mockResolvedValue({ orgId: 11, orgInvalid: false, teamId: 22, organizations: [] })
  getEntryTemplates.mockResolvedValue({ data: [] })
  api.mockImplementation(routeApi)
  const warmup = await mountSuspended(RosterPage)
  warmup.unmount()
})

describe('roster.vue — 選手の選択（CMP-261201-2239）', () => {
  beforeEach(() => {
    api.mockReset()
    api.mockImplementation(routeApi)
    handleApiError.mockReset()
    Object.values(notify).forEach((f) => f.mockReset())
    resolveContext.mockResolvedValue({ orgId: 11, orgInvalid: false, teamId: 22, organizations: [] })
    getEntryTemplates.mockResolvedValue({ data: [] })
    rosterResponse = rosterBody()
    state.query = { matchId: '5' }
    state.isAdmin = true
  })

  it('PS-001: 選手追加は候補から選び、userId=0 の行を作らない', async () => {
    const { vm } = await mountPage()
    expect(candidateCalls()).toHaveLength(1)

    vm.addPlayerFromCandidate(43)

    expect(vm.playerRows.map((r) => r.userId)).toEqual([42, 43])
    expect(vm.playerRows.some((r) => r.userId === 0)).toBe(false)
    expect(vm.playerRows[1]?.displayName).toBe('選手B')
  })

  it('PS-002: 氏名列に displayName が出る', async () => {
    const { wrapper } = await mountPage()
    expect(wrapper.find('[data-testid="roster-player-name"]').text()).toBe('選手A')
  })

  it('PS-003: 選択済みは候補から除外され、行削除で候補へ戻る', async () => {
    const { vm } = await mountPage()
    expect(vm.availableCandidates.map((c) => c.userId)).toEqual([43, 44])

    vm.addPlayerFromCandidate(43)
    expect(vm.availableCandidates.map((c) => c.userId)).toEqual([44])

    vm.removePlayer(0)
    expect(vm.availableCandidates.map((c) => c.userId)).toEqual([42, 44])
  })

  it('PS-004: 候補取得失敗で handleApiError が呼ばれ、追加できない', async () => {
    const err = new Error('boom')
    api.mockImplementation((url: string) => (url === CANDIDATES_URL ? Promise.reject(err) : Promise.resolve(rosterResponse)))
    const { vm } = await mountPage()

    expect(handleApiError).toHaveBeenCalledWith(err, expect.any(String))
    expect(vm.candidatesError).toBe(true)
    expect(vm.canAddPlayer).toBe(false)
  })

  it('PS-005: 一般メンバーは候補 API を呼ばない', async () => {
    state.isAdmin = false
    const { vm } = await mountPage()

    expect(candidateCalls()).toHaveLength(0)
    expect(vm.canAddPlayer).toBe(false)
  })

  it('PS-006: 不明行（userId<=0 / 氏名なし）は目印付きで表示され、削除できる', async () => {
    rosterResponse = rosterBody({
      players: [
        { id: 1, userId: 0, displayName: null, isStarter: true, jerseyNumber: 3, position: null, registrationNumber: null, uniformSetId: null },
        { id: 2, userId: 999, displayName: null, isStarter: true, jerseyNumber: 4, position: null, registrationNumber: null, uniformSetId: null },
        { id: 3, userId: 42, displayName: '選手A', isStarter: true, jerseyNumber: 5, position: null, registrationNumber: null, uniformSetId: null },
      ],
    })
    const { wrapper, vm } = await mountPage()

    expect(vm.isUnknownRow(vm.playerRows[0]!)).toBe(true)
    expect(vm.isUnknownRow(vm.playerRows[1]!)).toBe(true)
    expect(vm.isUnknownRow(vm.playerRows[2]!)).toBe(false)
    expect(wrapper.findAll('[data-testid="roster-unknown-player"]')).toHaveLength(2)
    expect(wrapper.text()).not.toContain('userId=')

    vm.removePlayer(0)
    expect(vm.playerRows.map((r) => r.userId)).toEqual([999, 42])
  })

  it('PS-007: テンプレ適用後も uniformSetId を保持し、スキップ件数があれば通知する', async () => {
    const { vm } = await mountPage()
    api.mockImplementation((url: string) => {
      if (url === CANDIDATES_URL) return Promise.resolve({ data: candidates })
      return Promise.resolve(rosterBody({
        skippedPlayerCount: 2,
        players: [
          { id: 9, userId: 43, displayName: '選手B', isStarter: true, jerseyNumber: 7, position: 'FW', registrationNumber: null, uniformSetId: 'uniform-1' },
        ],
      }))
    })
    vm.selectedTemplateId = 'tpl-1'
    await vm.applyTemplate()
    await settle()

    expect(vm.playerRows).toHaveLength(1)
    expect(vm.playerRows[0]?.uniformSetId).toBe('uniform-1')
    expect(vm.playerRows[0]?.displayName).toBe('選手B')
    expect(notify.warn).toHaveBeenCalledTimes(1)
  })

  it('PS-007b: スキップ件数が 0 なら警告を出さない', async () => {
    const { vm } = await mountPage()
    vm.selectedTemplateId = 'tpl-1'
    await vm.applyTemplate()
    await settle()

    expect(notify.warn).not.toHaveBeenCalled()
  })

  it.each([
    ['TOUR_021', 'not a team member'],
    ['TOUR_063', 'more than once'],
    ['TOUR_064', 'already registered for this match'],
  ])('PS-008: 提出失敗 %s は固有の文言を出す', async (code, fragment) => {
    const { vm } = await mountPage()
    api.mockImplementation((url: string) =>
      url === CANDIDATES_URL
        ? Promise.resolve({ data: candidates })
        : Promise.reject({ data: { error: { code, message: 'BE message' } }, statusCode: 422 }),
    )
    await vm.submitRoster()
    await settle()

    expect(notify.error).toHaveBeenCalledTimes(1)
    expect(String(notify.error.mock.calls[0]?.[0])).toContain(fragment)
  })

  it('PS-008b: テンプレ適用の失敗も TOUR_064 は固有の文言を出す', async () => {
    const { vm } = await mountPage()
    api.mockImplementation((url: string) =>
      url === CANDIDATES_URL
        ? Promise.resolve({ data: candidates })
        : Promise.reject({ data: { error: { code: 'TOUR_064', message: 'BE message' } }, statusCode: 409 }),
    )
    vm.selectedTemplateId = 'tpl-1'
    await vm.applyTemplate()
    await settle()

    expect(String(notify.error.mock.calls[0]?.[0])).toContain('already registered for this match')
  })

  it('PS-009: isStarter は null を送らず未指定は false、displayName は送らない', async () => {
    const { vm } = await mountPage()
    vm.addPlayerFromCandidate(43)
    api.mockClear()
    await vm.submitRoster()
    await settle()

    const put = api.mock.calls.find((c) => c[0] === ROSTER_URL && c[1]?.method === 'PUT')
    expect(put).toBeTruthy()
    const players = put![1].body.players as Array<Record<string, unknown>>
    expect(players.map((p) => p.userId)).toEqual([42, 43])
    expect(players.map((p) => p.isStarter)).toEqual([false, false])
    expect(players.every((p) => !('displayName' in p))).toBe(true)
  })

  it('PS-012: 不明行が残っている間は提出ボタンが無効で注意書きが出る。削除すると有効になり、提出 API は呼ばれない', async () => {
    rosterResponse = rosterBody({
      players: [
        { id: 1, userId: 0, displayName: null, isStarter: true, jerseyNumber: 3, position: null, registrationNumber: null, uniformSetId: null },
        { id: 3, userId: 42, displayName: '選手A', isStarter: true, jerseyNumber: 5, position: null, registrationNumber: null, uniformSetId: null },
      ],
    })
    const { wrapper, vm } = await mountPage()

    expect(vm.hasUnknownRows).toBe(true)
    expect(wrapper.find('[data-testid="roster-unknown-rows-notice"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="roster-submit"]').attributes('disabled')).toBeDefined()
    api.mockClear()
    await vm.submitRoster()
    expect(api.mock.calls.some((c) => c[1]?.method === 'PUT')).toBe(false)

    vm.removePlayer(0)
    await settle()
    expect(vm.hasUnknownRows).toBe(false)
    expect(wrapper.find('[data-testid="roster-unknown-rows-notice"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="roster-submit"]').attributes('disabled')).toBeUndefined()
  })

  it('PS-010: 締切後（locked）は候補 API を呼ばない', async () => {
    rosterResponse = rosterBody({ locked: true })
    const { vm } = await mountPage()

    expect(candidateCalls()).toHaveLength(0)
    expect(vm.canAddPlayer).toBe(false)
  })
})

describe('rosters.vue（主催者）— 表示名が解決できない選手', () => {
  it('PS-011: displayName が null の選手は「Unknown user」（不明なユーザー）と表示し、userId=… を出さない', async () => {
    state.query = { matchId: '5' }
    api.mockReset()
    api.mockResolvedValue({
      data: [
        {
          participantId: 1,
          teamId: 22,
          teamDisplayName: 'チームX',
          submitted: true,
          playerCount: 1,
          staffCount: 0,
          players: [
            { id: 1, userId: 999, displayName: null, isStarter: true, jerseyNumber: 3, position: null, registrationNumber: null, uniformSetId: null },
          ],
          staff: [],
        },
      ],
    })
    const wrapper = await mountSuspended(RostersPage)
    await settle()
    ;(wrapper.vm as unknown as { expandedTeamId: number | null }).expandedTeamId = 22
    await settle()

    expect(wrapper.text()).toContain('Unknown user')
    expect(wrapper.text()).not.toContain('userId=')
  })
})
