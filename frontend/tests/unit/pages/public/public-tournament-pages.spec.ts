import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h, onErrorCaptured, ref, Suspense, watch, type Component } from 'vue'
import PublicTournamentListPage from '~/pages/public/organizations/[slug]/tournaments/index.vue'
import PublicTournamentDetailPage from '~/pages/public/organizations/[slug]/tournaments/[tId].vue'
import { matchesExtendedScopeClosure } from '~/constants/featureGates'

/**
 * CMP-261216-1827 PR-2（FE）大会の公開ページ（一覧・詳細）。
 *
 * 各 AC の確かめ方:
 *   AC-16 vitest（一覧は数値の組織 ID で公開 API を呼び、返った大会名を出す）＋ 実機 E2E（JS 無しの HTML に公開大会名が入り、非公開大会名は入らない）
 *   AC-17 vitest（部門タブ・順位表・節ごとの結果・形式ごとのマトリクス／ブラケット）＋ 実機 E2E（SSR の HTML）
 *   AC-19 vitest（0 件・未計算・名前 null・日時 null）
 *   AC-20 vitest（大会 API の 5xx・通信失敗で 404 にせず再試行。部門ごとの失敗の切り分け）
 *   AC-21 vitest（createError の statusCode）＋ 実機 E2E（HTTP ステータス）
 *   AC-22 vitest（useSeoPublicPage・useSeoMeta に渡す値。404 では呼ばない）＋ 実機 E2E（head のタグ）
 *   AC-23 vitest（閉鎖中は大会 API を呼ばない・閉鎖表に新ルートが載る）＋ 実機 E2E（閉鎖中の SSR 404）
 *   AC-26 vitest（初期表示の API 呼び出し回数が部門数に比例しない）
 */

const mocks = vi.hoisted(() => ({
  params: { slug: 'org-a', tId: '7' } as Record<string, string>,
  query: {} as Record<string, string>,
  fetchPublicOrganization: vi.fn(),
  getPublicTournaments: vi.fn(),
  getPublicTournament: vi.fn(),
  getPublicDivisions: vi.fn(),
  getPublicParticipants: vi.fn(),
  getPublicMatchdays: vi.fn(),
  getPublicStandings: vi.fn(),
  getPublicMatrix: vi.fn(),
  getPublicBracket: vi.fn(),
  getPublicRankings: vi.fn(),
  seoPublic: vi.fn(),
  seoMeta: vi.fn(),
  showError: vi.fn(),
  setResponseStatus: vi.fn(),
}))
mockNuxtImport('setResponseStatus', () => (code: number) => mocks.setResponseStatus(code))
mockNuxtImport('showError', () => (e: unknown) => mocks.showError(e))

mockNuxtImport('useRoute', () => () => ({ params: mocks.params, query: mocks.query, path: '/public' }))
mockNuxtImport('useI18n', () => () => ({
  t: (key: string, params?: Record<string, unknown>) => (params ? `${key}:${JSON.stringify(params)}` : key),
  locale: ref('ja'),
}))
mockNuxtImport('useDatetime', () => () => ({
  formatDate: (s: string | null | undefined) => (s ? `date(${s})` : ''),
  formatDateTime: (s: string | null | undefined) => (s ? `datetime(${s})` : ''),
  formatCalendarDay: (s: string | null | undefined) => (s ? `day(${s})` : ''),
  formatCalendarDayRange: (a: string | null | undefined, b: string | null | undefined) => `range(${a}~${b})`,
}))
mockNuxtImport('useSeoPublicPage', () => (opts: unknown) => {
  mocks.seoPublic(opts)
  return { canonicalUrl: ref('https://example.test/x'), baseUrl: ref('https://example.test') }
})
mockNuxtImport('useSeoMeta', () => (opts: unknown) => {
  mocks.seoMeta(opts)
})
mockNuxtImport('usePublicApi', () => () => ({ fetchPublicOrganization: mocks.fetchPublicOrganization }))
mockNuxtImport('useTournamentBase', () => () => ({
  getPublicTournaments: mocks.getPublicTournaments,
  getPublicTournament: mocks.getPublicTournament,
  getPublicDivisions: mocks.getPublicDivisions,
  getPublicParticipants: mocks.getPublicParticipants,
  getPublicMatchdays: mocks.getPublicMatchdays,
  getPublicStandings: mocks.getPublicStandings,
  getPublicMatrix: mocks.getPublicMatrix,
  getPublicBracket: mocks.getPublicBracket,
  getPublicRankings: mocks.getPublicRankings,
}))
// 本物の useAsyncData と同じく、失敗は error に入れて投げない（ページが error を読んで 404 / 再試行を決める）。
mockNuxtImport('useAsyncData', () => async (_key: string, fn: () => Promise<unknown>, opts?: { default?: () => unknown, watch?: unknown[] }) => {
  const data = ref(opts?.default ? opts.default() : null)
  const error = ref<unknown>(null)
  const run = async () => {
    try {
      data.value = await fn()
      error.value = null
    }
    catch (e) {
      error.value = e
      data.value = opts?.default ? opts.default() : null
    }
  }
  // watch は await より前に張る（await の後だとコンポーネントのスコープを外れ、unmount で止まらず後のテストへ漏れる）。
  if (opts?.watch?.length) watch(opts.watch as never, run)
  await run()
  return { data, error, refresh: run, status: ref('success') }
})

// ===== データ =====

const ORG = { id: 42, slug: 'org-a', name: '組織A', bannerUrl: null, iconUrl: null }

function httpError(status: number) {
  return Object.assign(new Error(`HTTP ${status}`), { statusCode: status, response: { status } })
}

function tournament(format: 'LEAGUE' | 'KNOCKOUT' | 'GROUP_KNOCKOUT', extra: Record<string, unknown> = {}) {
  return {
    id: 7, organizationId: 42, name: `大会-${format}`, description: null, format, status: 'IN_PROGRESS',
    season: '2026', startDate: '2026-04-01', endDate: '2026-06-30', scoring: { hasSets: false },
    tiebreakers: [], statDefs: [], ...extra,
  }
}

const DIVISIONS = [
  { id: 11, name: '1部', level: 1, sortOrder: 0 },
  { id: 12, name: '2部', level: 2, sortOrder: 0 },
]

function standingsOf(divId: number) {
  if (divId === 12) {
    return [{ team: { participantId: 201, displayName: '二部チーム', teamSlug: null }, rank: 1, played: 1, wins: 1, draws: 0, losses: 0, scoreDifference: 1, points: 3, form: 'W' }]
  }
  return [
    { team: { participantId: 101, displayName: 'チームA', teamSlug: 'team-a' }, rank: 1, played: 1, wins: 1, draws: 0, losses: 0, scoreDifference: 1, points: 3, form: 'W' },
    // D-3: アーカイブ済み・非加盟のチームは名前 null
    { team: { participantId: 102, displayName: null, teamSlug: null }, rank: 2, played: 1, wins: 0, draws: 0, losses: 1, scoreDifference: -1, points: 0, form: 'L' },
  ]
}

function matchdaysOf(divId: number) {
  return [{
    id: divId * 100 + 1, name: '第1節', matchdayNumber: 1, scheduledDate: null, status: 'COMPLETED',
    matches: [{
      id: divId * 1000 + 1, matchdayId: divId * 100 + 1, matchNumber: 1, scheduledDatetime: null, venue: null,
      home: { participantId: divId === 12 ? 201 : 101, displayName: divId === 12 ? '二部チーム' : 'チームA', teamSlug: null },
      away: { participantId: divId === 12 ? 202 : 102, displayName: null, teamSlug: null },
      homeScore: 2, awayScore: 1, status: 'COMPLETED', result: 'HOME_WIN', winnerParticipantId: divId === 12 ? 201 : 101,
      nextMatchId: null, nextMatchSlot: null,
    }],
  }]
}

function knockoutMatchdays() {
  return [
    {
      id: 601, name: '準決勝', matchdayNumber: 1, scheduledDate: null, status: 'COMPLETED',
      matches: [
        { id: 6001, matchdayId: 601, matchNumber: 1, home: { participantId: 1, displayName: 'KO-A' }, away: { participantId: 2, displayName: 'KO-B' }, homeScore: 3, awayScore: 0, status: 'COMPLETED', winnerParticipantId: 1, nextMatchId: 6003, nextMatchSlot: 'HOME' },
        // BYE（相手の枠が null）
        { id: 6002, matchdayId: 601, matchNumber: 2, home: { participantId: 3, displayName: 'KO-C' }, away: null, homeScore: null, awayScore: null, status: 'SCHEDULED', winnerParticipantId: 3, nextMatchId: 6003, nextMatchSlot: 'AWAY' },
      ],
    },
    {
      id: 602, name: '決勝', matchdayNumber: 2, scheduledDate: null, status: 'SCHEDULED',
      matches: [
        { id: 6003, matchdayId: 602, matchNumber: 1, home: { participantId: 1, displayName: 'KO-A' }, away: null, homeScore: null, awayScore: null, status: 'SCHEDULED', winnerParticipantId: null, nextMatchId: null, nextMatchSlot: null },
      ],
    },
  ]
}

function matrixOf(divId: number) {
  if (divId === 12) return { participants: [{ participantId: 201, displayName: '二部チーム' }, { participantId: 202, displayName: '二部B' }], cells: {} }
  return {
    participants: [{ participantId: 101, displayName: 'チームA', teamSlug: 'team-a' }, { participantId: 102, displayName: null, teamSlug: null }],
    cells: { '101_102': { matchId: 11001, homeScore: 2, awayScore: 1, result: 'HOME_WIN' } },
  }
}

function setupDetail(format: 'LEAGUE' | 'KNOCKOUT' | 'GROUP_KNOCKOUT', divisions = DIVISIONS) {
  mocks.getPublicTournament.mockResolvedValue({ data: tournament(format) })
  mocks.getPublicDivisions.mockResolvedValue({ data: divisions })
  mocks.getPublicStandings.mockImplementation(async (_o: number, _t: number, d: number) => ({ data: standingsOf(d) }))
  mocks.getPublicMatchdays.mockImplementation(async (_o: number, _t: number, d: number) => ({ data: format === 'LEAGUE' ? matchdaysOf(d) : knockoutMatchdays() }))
  mocks.getPublicMatrix.mockImplementation(async (_o: number, _t: number, d: number) => ({ data: matrixOf(d) }))
}

const LIST = {
  data: [
    { id: 7, organizationId: 42, name: '春季リーグ', format: 'LEAGUE', status: 'IN_PROGRESS', season: '2026', startDate: '2026-04-01', endDate: '2026-06-30' },
    { id: 8, organizationId: 42, name: '日付未定カップ', format: 'KNOCKOUT', status: 'OPEN', season: null, startDate: null, endDate: null },
  ],
  meta: { total: 2, page: 0, size: 20, totalPages: 1 },
}

// 前のテストで mount したページの watch（閉鎖状態・組織）が後のテストの API 呼び出しに混ざらないよう、毎回 unmount する。
const mounted: Array<{ unmount: () => void }> = []

async function render(page: Component) {
  const w = await mountSuspended(page)
  mounted.push(w)
  await flushPromises()
  return w
}

/**
 * setup で投げた createError の statusCode（投げなければ null）。
 * ページの setup で投げたエラーは mount の呼び出し元には届かないので、親の onErrorCaptured で受ける
 * （reserved-slug-not-found.spec.ts と同じ作法）。
 */
async function renderAndCatch(page: Component): Promise<number | null> {
  let captured: unknown = null
  const Host = defineComponent({
    setup() {
      // 最初のエラー（setup の createError）を取る。後に続く描画の巻き添えエラーで上書きしない。
      onErrorCaptured((e) => {
        if (captured == null) captured = e
        return false
      })
      return () => h(Suspense, null, { default: () => h(page) })
    },
  })
  const w = await mountSuspended(Host)
  mounted.push(w)
  await flushPromises()
  if (captured == null) return null
  return (captured as { statusCode?: number }).statusCode ?? -1
}

beforeEach(() => {
  for (const f of Object.values(mocks)) if (typeof f === 'function' && 'mockReset' in f) (f as ReturnType<typeof vi.fn>).mockReset()
  mocks.params = { slug: 'org-a', tId: '7' }
  mocks.query = {}
  mocks.fetchPublicOrganization.mockResolvedValue(ORG)
  mocks.getPublicTournaments.mockResolvedValue(LIST)
  useFeatureFlagStore().closureState = 'open'
})
afterEach(() => {
  while (mounted.length) mounted.pop()!.unmount()
  vi.clearAllMocks()
})

describe('AC-16 公開大会一覧 /public/organizations/{slug}/tournaments', () => {
  it('AC-16 slug から公開組織 API で数値 ID を得て、その数値で公開一覧を呼び、大会名と詳細へのリンクを出す（vitest。SSR の HTML は実機 E2E）', async () => {
    const w = await render(PublicTournamentListPage)
    expect(mocks.fetchPublicOrganization).toHaveBeenCalledWith('org-a')
    expect(mocks.getPublicTournaments).toHaveBeenCalledWith(42, 0, 20)
    const items = w.findAll('[data-testid="public-tournament-item"]')
    expect(items).toHaveLength(2)
    expect(w.text()).toContain('春季リーグ')
    expect(w.find('a[href="/public/organizations/org-a/tournaments/7"]').exists()).toBe(true)
  })
})

describe('AC-17 公開大会詳細 /public/organizations/{slug}/tournaments/{tId}', () => {
  it('AC-17 部門タブを出し、選択中の部門の順位表と節ごとの対戦・スコアを出す（LEAGUE はマトリクス、ブラケットは出さない）', async () => {
    setupDetail('LEAGUE')
    const w = await render(PublicTournamentDetailPage)
    expect(w.text()).toContain('大会-LEAGUE')
    expect(w.text()).toContain('1部')
    expect(w.text()).toContain('2部')
    expect(w.find('[data-testid="standings-table"]').exists()).toBe(true)
    expect(w.find('[data-testid="tournament-matchday-results"]').text()).toContain('2 - 1')
    expect(w.find('[data-testid="matrix-table"]').exists()).toBe(true)
    expect(w.find('[data-testid="tournament-bracket"]').exists()).toBe(false)
    expect(mocks.getPublicStandings).toHaveBeenCalledWith(42, 7, 11)
    expect(mocks.getPublicMatchdays).toHaveBeenCalledWith(42, 7, 11)
    expect(mocks.getPublicMatrix).toHaveBeenCalledWith(42, 7, 11)
  })

  it('AC-17 部門タブを押すとその部門を取得して切り替える', async () => {
    setupDetail('LEAGUE')
    const w = await render(PublicTournamentDetailPage)
    const tab = w.findAll('[role="tab"]').find(t => t.text() === '2部')!
    await tab.trigger('click')
    await flushPromises()
    expect(mocks.getPublicStandings).toHaveBeenCalledWith(42, 7, 12)
    expect(w.text()).toContain('二部チーム')
  })

  it('AC-17 クエリ division で初期の部門を選べる', async () => {
    setupDetail('LEAGUE')
    mocks.query = { division: '12' }
    await render(PublicTournamentDetailPage)
    expect(mocks.getPublicStandings).toHaveBeenCalledWith(42, 7, 12)
    expect(mocks.getPublicStandings).not.toHaveBeenCalledWith(42, 7, 11)
  })

  it('AC-17 KNOCKOUT はブラケットを出し、マトリクスは出さず呼ばない', async () => {
    setupDetail('KNOCKOUT')
    const w = await render(PublicTournamentDetailPage)
    const bracket = w.find('[data-testid="tournament-bracket"]')
    expect(bracket.exists()).toBe(true)
    expect(bracket.text()).toContain('準決勝')
    expect(bracket.text()).toContain('決勝')
    expect(bracket.text()).toContain('KO-A')
    expect(w.find('[data-testid="matrix-table"]').exists()).toBe(false)
    expect(mocks.getPublicMatrix).not.toHaveBeenCalled()
  })

  // AC-17 は殿の裁定で読み替え: GROUP_KNOCKOUT は部門ごとに、行き先で結ばれた試合がある部門はトーナメント表、無い部門はマトリクス
  // （F08.7: グループと決勝トーナメントは部門で分ける。BE は GROUP_KNOCKOUT の全部門をリーグとして生成する）。
  it('AC-17 GROUP_KNOCKOUT は部門ごとに出し分ける: 行き先で結ばれた試合が無い部門は順位表＋マトリクス、ある部門はトーナメント表', async () => {
    setupDetail('GROUP_KNOCKOUT')
    // 11 = グループ（リーグ生成どおり nextMatchId 無し）、12 = 決勝トーナメント（nextMatchId で結ばれた試合あり）
    mocks.getPublicMatchdays.mockImplementation(async (_o: number, _t: number, d: number) => ({ data: d === 12 ? knockoutMatchdays() : matchdaysOf(d) }))
    const w = await render(PublicTournamentDetailPage)
    expect(w.find('[data-testid="matrix-table"]').exists()).toBe(true)
    expect(w.find('[data-testid="standings-table"]').exists()).toBe(true)
    expect(w.find('[data-testid="tournament-bracket"]').exists()).toBe(false)
    expect(w.find('[data-testid="tournament-matchday-results"]').exists()).toBe(true)

    await w.findAll('[role="tab"]').find(t => t.text() === '2部')!.trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="tournament-bracket"]').text()).toContain('決勝')
    expect(w.find('[data-testid="matrix-table"]').exists()).toBe(false)
    expect(w.find('[data-testid="tournament-matchday-results"]').exists()).toBe(true)
  })

  it('AC-17 GROUP_KNOCKOUT で全部門がリーグ生成（行き先の無い試合だけ）ならトーナメント表は出さずマトリクス', async () => {
    setupDetail('GROUP_KNOCKOUT')
    mocks.getPublicMatchdays.mockImplementation(async (_o: number, _t: number, d: number) => ({ data: matchdaysOf(d) }))
    const w = await render(PublicTournamentDetailPage)
    expect(w.find('[data-testid="matrix-table"]').exists()).toBe(true)
    expect(w.find('[data-testid="tournament-bracket"]').exists()).toBe(false)
    expect(w.text()).not.toContain('tournament.publicPage.bracketEmpty')
  })
})

describe('AC-19 0 件・未計算・名前 null・日時 null', () => {
  it('AC-19 一覧 0 件は空状態', async () => {
    mocks.getPublicTournaments.mockResolvedValue({ data: [], meta: { total: 0, page: 0, size: 20, totalPages: 0 } })
    const w = await render(PublicTournamentListPage)
    expect(w.find('[data-testid="public-tournament-empty"]').exists()).toBe(true)
    expect(w.findAll('[data-testid="public-tournament-item"]')).toHaveLength(0)
  })

  it('AC-19 一覧の日付・シーズンが null の大会は「—」', async () => {
    const w = await render(PublicTournamentListPage)
    const item = w.findAll('[data-testid="public-tournament-item"]')[1]!
    expect(item.text()).toContain('日付未定カップ')
    expect(item.text()).toContain('—')
    expect(item.text()).not.toContain('null')
  })

  // 名前 null は「—」ではなく中立な語（非表示のチーム）。「—」は値の欠け・対戦表の対角と見分けがつかない（CMP-261216-1827 確認アリシゼーション B）
  it('AC-19 名前 null のチームは順位表・結果・マトリクスで「非表示のチーム」、日時 null は日付未定', async () => {
    setupDetail('LEAGUE')
    const w = await render(PublicTournamentDetailPage)
    expect(w.find('[data-testid="standings-table"]').text()).toContain('tournament.publicPage.hiddenTeam')
    const results = w.find('[data-testid="tournament-matchday-results"]')
    expect(results.text()).toContain('tournament.publicPage.hiddenTeam')
    expect(results.text()).toContain('match.fixtures.date_tbd')
    expect(w.find('[data-testid="matrix-table"]').text()).toContain('tournament.publicPage.hiddenTeam')
    expect(w.text()).not.toContain('null')
    expect(w.text()).not.toContain('undefined')
  })

  it('AC-19 順位未計算（順位表 0 件）・節 0 件・部門 0 件は空状態', async () => {
    setupDetail('LEAGUE')
    mocks.getPublicStandings.mockResolvedValue({ data: [] })
    mocks.getPublicMatchdays.mockResolvedValue({ data: [] })
    mocks.getPublicMatrix.mockResolvedValue({ data: { participants: [], cells: {} } })
    const w = await render(PublicTournamentDetailPage)
    expect(w.text()).toContain('tournament.standings.empty')
    expect(w.text()).toContain('match.fixtures.empty')
    expect(w.text()).toContain('tournament.matrix.empty')

    setupDetail('LEAGUE', [])
    const w2 = await render(PublicTournamentDetailPage)
    expect(w2.text()).toContain('tournament.publicPage.noDivisions')
    expect(mocks.getPublicStandings).toHaveBeenCalledTimes(1)
  })

  it('AC-19 KNOCKOUT で試合が無ければブラケットは空状態、BYE の枠は未定', async () => {
    setupDetail('KNOCKOUT')
    const w = await render(PublicTournamentDetailPage)
    expect(w.find('[data-testid="tournament-bracket"]').text()).toContain('match.fixtures.tbd_participant')
    mocks.getPublicMatchdays.mockResolvedValue({ data: [] })
    const w2 = await render(PublicTournamentDetailPage)
    expect(w2.text()).toContain('tournament.publicPage.bracketEmpty')
  })
})

describe('AC-20 組織は取れて大会 API だけ失敗したときは 404 にせず再試行', () => {
  it.each([
    ['5xx', () => httpError(503)],
    ['ネットワーク失敗', () => new TypeError('fetch failed')],
  ])('AC-20 一覧の %s: 404 にせず再試行ボタン付きのエラーを出し、再試行で出る', async (_l, makeError) => {
    mocks.getPublicTournaments.mockRejectedValueOnce(makeError())
    expect(await renderAndCatch(PublicTournamentListPage)).toBeNull()

    mocks.getPublicTournaments.mockRejectedValueOnce(makeError())
    const w3 = await render(PublicTournamentListPage)
    const err = w3.find('[data-testid="public-tournament-load-error"]')
    expect(err.exists()).toBe(true)
    await w3.find('[data-testid="public-tournament-load-error-retry"]').trigger('click')
    await flushPromises()
    expect(w3.findAll('[data-testid="public-tournament-item"]')).toHaveLength(2)
  })

  it('AC-20 詳細の大会 API が 5xx: 404 にせず再試行ボタン付きのエラー', async () => {
    setupDetail('LEAGUE')
    mocks.getPublicTournament.mockRejectedValueOnce(httpError(500))
    const status = await renderAndCatch(PublicTournamentDetailPage)
    expect(status).toBeNull()

    mocks.getPublicTournament.mockRejectedValueOnce(httpError(500))
    const w = await render(PublicTournamentDetailPage)
    expect(w.find('[data-testid="public-tournament-load-error"]').exists()).toBe(true)
    await w.find('[data-testid="public-tournament-load-error-retry"]').trigger('click')
    await flushPromises()
    expect(w.text()).toContain('大会-LEAGUE')
  })

  it('AC-20 一つの部門だけ失敗しても他の部門は出し、その部門は再試行できる', async () => {
    setupDetail('LEAGUE')
    const ok = mocks.getPublicStandings.getMockImplementation()!
    mocks.getPublicStandings.mockImplementation(async (o: number, t: number, d: number) => {
      if (d === 11) throw httpError(502)
      return ok(o, t, d)
    })
    const w = await render(PublicTournamentDetailPage)
    expect(w.find('[data-testid="public-division-load-error"]').exists()).toBe(true)
    // 他の部門へ切り替えると出る
    await w.findAll('[role="tab"]').find(t => t.text() === '2部')!.trigger('click')
    await flushPromises()
    expect(w.text()).toContain('二部チーム')
    // 元の部門へ戻って再試行すると出る
    mocks.getPublicStandings.mockImplementation(ok)
    await w.findAll('[role="tab"]').find(t => t.text() === '1部')!.trigger('click')
    await flushPromises()
    await w.find('[data-testid="public-division-load-error-retry"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="standings-table"]').text()).toContain('チームA')
  })
})

describe('AC-21 直打ちの 404 と 429', () => {
  it.each([
    ['非公開・別組織・存在しない大会 ID（大会 API が 404）', () => mocks.getPublicTournament.mockRejectedValue(httpError(404)), 404],
    ['非公開の組織（公開組織 API が 404）', () => mocks.fetchPublicOrganization.mockRejectedValue(httpError(404)), 404],
    ['部門一覧が 404', () => mocks.getPublicDivisions.mockRejectedValue(httpError(404)), 404],
    ['429', () => mocks.getPublicTournament.mockRejectedValue(httpError(429)), 429],
  ])('AC-21 詳細: %s → statusCode %s', async (_l, arrange, expected) => {
    setupDetail('LEAGUE')
    arrange()
    expect(await renderAndCatch(PublicTournamentDetailPage)).toBe(expected)
  })

  it('AC-21 数値でない大会 ID は API を呼ばずに 404', async () => {
    setupDetail('LEAGUE')
    mocks.params = { slug: 'org-a', tId: 'abc' }
    expect(await renderAndCatch(PublicTournamentDetailPage)).toBe(404)
    expect(mocks.getPublicTournament).not.toHaveBeenCalled()
  })

  it.each([
    ['公開組織 API が 404', () => mocks.fetchPublicOrganization.mockRejectedValue(httpError(404)), 404],
    ['一覧 API が 404（PUBLIC_001）', () => mocks.getPublicTournaments.mockRejectedValue(httpError(404)), 404],
    ['429', () => mocks.getPublicTournaments.mockRejectedValue(httpError(429)), 429],
  ])('AC-21 一覧: %s → statusCode %s', async (_l, arrange, expected) => {
    arrange()
    expect(await renderAndCatch(PublicTournamentListPage)).toBe(expected)
  })

  it('AC-21 予約語 slug は API を呼ばずに 404', async () => {
    mocks.params = { slug: 'search', tId: '7' }
    expect(await renderAndCatch(PublicTournamentListPage)).toBe(404)
    expect(await renderAndCatch(PublicTournamentDetailPage)).toBe(404)
    expect(mocks.fetchPublicOrganization).not.toHaveBeenCalled()
  })
})

describe('AC-20 / AC-22 5xx・通信失敗の SSR は HTTP 503 で、SEO を出さない', () => {
  it.each([
    ['一覧: 一覧 API が 503', () => mocks.getPublicTournaments.mockRejectedValue(httpError(503)), 'list'],
    ['一覧: 組織 API が通信失敗', () => mocks.fetchPublicOrganization.mockRejectedValue(new TypeError('fetch failed')), 'list'],
    ['詳細: 大会 API が 500', () => mocks.getPublicTournament.mockRejectedValue(httpError(500)), 'detail'],
    ['詳細: 部門一覧が通信失敗', () => mocks.getPublicDivisions.mockRejectedValue(new TypeError('fetch failed')), 'detail'],
  ] as const)('AC-20 AC-22 %s: 503 を返し、title・OGP・canonical・hreflang を出さない（再試行の表示は出す）', async (_l, arrange, which) => {
    setupDetail('LEAGUE')
    arrange()
    const w = await render(which === 'detail' ? PublicTournamentDetailPage : PublicTournamentListPage)
    expect(mocks.setResponseStatus).toHaveBeenCalledWith(503)
    // SEO は登録だけして中身を出さない（canonical・hreflang は enabled=false、title・OGP は undefined）
    const opts = mocks.seoPublic.mock.calls.at(-1)?.[0] as { enabled: () => boolean }
    expect(opts.enabled()).toBe(false)
    const meta = mocks.seoMeta.mock.calls.at(-1)?.[0] as Record<string, () => unknown>
    for (const [key, getter] of Object.entries(meta)) expect(getter(), key).toBeUndefined()
    expect(w.find('[data-testid="public-tournament-load-error"]').exists()).toBe(true)
    // index させない（robots の noindex が head に付く）
    await new Promise(r => setTimeout(r, 30))
    expect(document.head.querySelector('meta[name="robots"]')?.getAttribute('content')).toBe('noindex, nofollow')

    // 再試行で取れたら SEO を出す（noindex も外れる）
    mocks.getPublicTournaments.mockResolvedValue(LIST)
    mocks.fetchPublicOrganization.mockResolvedValue(ORG)
    mocks.getPublicTournament.mockResolvedValue({ data: tournament('LEAGUE') })
    mocks.getPublicDivisions.mockResolvedValue({ data: DIVISIONS })
    await w.find('[data-testid="public-tournament-load-error-retry"]').trigger('click')
    await flushPromises()
    await flushPromises()
    expect(w.find('[data-testid="public-tournament-load-error"]').exists()).toBe(false)
    expect(opts.enabled()).toBe(true)
    await new Promise(r => setTimeout(r, 30))
    expect(document.head.querySelector('meta[name="robots"]')).toBeNull()
    expect(meta.title!()).toBeTruthy()
    expect(meta.ogUrl!()).toBe('https://example.test/x')
  })

  it('AC-22 取れたときは 503 にせず、noindex も付けない', async () => {
    setupDetail('LEAGUE')
    await render(PublicTournamentDetailPage)
    await render(PublicTournamentListPage)
    await new Promise(r => setTimeout(r, 30))
    expect(document.head.querySelector('meta[name="robots"]')).toBeNull()
    expect(mocks.setResponseStatus).not.toHaveBeenCalled()
    expect(mocks.seoPublic).toHaveBeenCalledTimes(2)
  })
})

describe('AC-21 SSR の後に返った 404・429（閉鎖状態が後から開と分かったとき）', () => {
  it.each([
    ['詳細: 大会が 404', () => mocks.getPublicTournament.mockRejectedValue(httpError(404)), 'detail', 404],
    ['詳細: 組織が 404', () => mocks.fetchPublicOrganization.mockRejectedValue(httpError(404)), 'detail', 404],
    ['一覧: 一覧が 429', () => mocks.getPublicTournaments.mockRejectedValue(httpError(429)), 'list', 429],
  ] as const)('AC-21 %s は再試行の表示にせずエラーページ（showError の statusCode）', async (_l, arrange, which, expected) => {
    useFeatureFlagStore().closureState = 'unknown'
    setupDetail('LEAGUE')
    arrange()
    const w = await render(which === 'detail' ? PublicTournamentDetailPage : PublicTournamentListPage)
    expect(mocks.showError).not.toHaveBeenCalled()
    useFeatureFlagStore().closureState = 'open'
    await flushPromises()
    await flushPromises()
    expect(mocks.showError).toHaveBeenCalledTimes(1)
    expect((mocks.showError.mock.calls[0]![0] as { statusCode: number }).statusCode).toBe(expected)
    expect(w.find('[data-testid="public-tournament-load-error"]').exists()).toBe(false)
  })
})

describe('AC-22 SEO（title・description・OGP・canonical・hreflang）', () => {
  function lastSeo() {
    const opts = mocks.seoPublic.mock.calls.at(-1)?.[0] as { canonicalPath: string | (() => string), title: () => string, description: () => string }
    const meta = mocks.seoMeta.mock.calls.at(-1)?.[0] as Record<string, unknown>
    const val = (v: unknown) => (typeof v === 'function' ? (v as () => unknown)() : v)
    return { path: val(opts.canonicalPath), title: val(opts.title), description: val(opts.description), meta: Object.fromEntries(Object.entries(meta).map(([k, v]) => [k, val(v)])) }
  }

  it('AC-22 一覧: canonical・title・description と OGP を出す', async () => {
    await render(PublicTournamentListPage)
    const seo = lastSeo()
    expect(seo.path).toBe('/public/organizations/org-a/tournaments')
    expect(seo.title).toContain('組織A')
    expect(seo.description).toContain('組織A')
    expect(seo.meta.ogTitle).toBe(seo.title)
    expect(seo.meta.ogUrl).toBe('https://example.test/x')
    expect(seo.meta.title).toBe(seo.title)
  })

  it('AC-22 詳細: canonical・title（大会名と組織名）・description と OGP を出す', async () => {
    setupDetail('LEAGUE')
    await render(PublicTournamentDetailPage)
    const seo = lastSeo()
    expect(seo.path).toBe('/public/organizations/org-a/tournaments/7')
    expect(seo.title).toContain('大会-LEAGUE')
    expect(seo.title).toContain('組織A')
    expect(seo.meta.ogDescription).toBe(seo.description)
    expect(seo.meta.ogType).toBe('website')
  })

  it('AC-22 404 には出さない', async () => {
    setupDetail('LEAGUE')
    mocks.getPublicTournament.mockRejectedValue(httpError(404))
    await renderAndCatch(PublicTournamentDetailPage)
    expect(mocks.seoPublic).not.toHaveBeenCalled()
    expect(mocks.seoMeta).not.toHaveBeenCalled()
  })
})

describe('AC-23 先行リリースの閉鎖', () => {
  it('AC-23 新ルートは閉鎖表に載る（SSR の 404 は feature-gate と Nitro の閉鎖が返す。実機 E2E でも確かめる）', () => {
    expect(matchesExtendedScopeClosure('/public/organizations/org-a/tournaments')).toBe(true)
    expect(matchesExtendedScopeClosure('/public/organizations/org-a/tournaments/7')).toBe(true)
    expect(matchesExtendedScopeClosure('/public/organizations/org-a')).toBe(false)
    expect(matchesExtendedScopeClosure('/public/organizations/org-a/posts/1')).toBe(false)
  })

  it.each([['closed'], ['unknown']] as const)('AC-23 閉鎖状態 %s ではページ自身も大会 API を呼ばない', async (state) => {
    useFeatureFlagStore().closureState = state
    setupDetail('LEAGUE')
    await renderAndCatch(PublicTournamentListPage)
    await renderAndCatch(PublicTournamentDetailPage)
    expect(mocks.getPublicTournaments).not.toHaveBeenCalled()
    expect(mocks.getPublicTournament).not.toHaveBeenCalled()
    expect(mocks.getPublicDivisions).not.toHaveBeenCalled()
    expect(mocks.getPublicStandings).not.toHaveBeenCalled()
  })
})

describe('AC-26 詳細の初期表示の API 呼び出しは部門数に比例しない', () => {
  it('AC-26 部門 6 つでも、呼ぶのは大会・部門一覧と選択中の部門の分だけ', async () => {
    const many = Array.from({ length: 6 }, (_, i) => ({ id: 11 + i, name: `${i + 1}部`, level: i + 1, sortOrder: 0 }))
    setupDetail('GROUP_KNOCKOUT', many)
    await render(PublicTournamentDetailPage)
    expect(mocks.fetchPublicOrganization).toHaveBeenCalledTimes(1)
    expect(mocks.getPublicTournament).toHaveBeenCalledTimes(1)
    expect(mocks.getPublicDivisions).toHaveBeenCalledTimes(1)
    expect(mocks.getPublicStandings).toHaveBeenCalledTimes(1)
    expect(mocks.getPublicMatchdays).toHaveBeenCalledTimes(1)
    expect(mocks.getPublicMatrix).toHaveBeenCalledTimes(1)
    expect(mocks.getPublicParticipants).not.toHaveBeenCalled()
    expect(mocks.getPublicBracket).not.toHaveBeenCalled()
    expect(mocks.getPublicRankings).not.toHaveBeenCalled()
    // 集計区分（未認証 1 分 20 回）に数える API は 1 表示あたり 3 本（順位表・節・マトリクス）
    const aggregate = mocks.getPublicStandings.mock.calls.length + mocks.getPublicMatchdays.mock.calls.length
      + mocks.getPublicMatrix.mock.calls.length + mocks.getPublicBracket.mock.calls.length
    expect(aggregate).toBeLessThanOrEqual(3)
  })

  it('AC-26 同じ部門へ戻っても取り直さない', async () => {
    setupDetail('LEAGUE')
    const w = await render(PublicTournamentDetailPage)
    await w.findAll('[role="tab"]').find(t => t.text() === '2部')!.trigger('click')
    await flushPromises()
    await w.findAll('[role="tab"]').find(t => t.text() === '1部')!.trigger('click')
    await flushPromises()
    expect(mocks.getPublicStandings).toHaveBeenCalledTimes(2)
  })
})
