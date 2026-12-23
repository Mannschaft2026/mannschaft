// @vitest-environment node
// このテストはモックした useApi しか触らないため Nuxt ランタイムを必要としない。
// 既定の environment: 'nuxt' は 1 ファイルごとに Nuxt 環境を構築するため、
// 同時に重いビルドが走っている環境では setup フックが 120 秒でタイムアウトし
// テスト本体が 1 件も実行されない。不要な環境を要求しないことで確実に実行させる。
import { describe, it, expect, beforeEach, vi } from 'vitest'

/**
 * useHourlyRateMemberPage ユニットテスト（CMP-260912-1525）。
 *
 * <h2>モックは実 API のレスポンス形状に合わせること【重要】</h2>
 * 一括取得の 2 経路は BE の共通ラッパー
 * `com.mannschaft.app.common.ApiResponse` を使うので、body は **`{ data: [...] }` のみ**で
 * `meta` は付かない（ページング経路の `PagedResponse` とは別物）。
 * 以下のモックはその形で書いてある。自分の実装に合わせてモックを書くと欠陥を追認する。
 *
 * <h2>何を固定しているか</h2>
 * 以前は 1 ページずつサーバーに要求していた。`TeamService#getMembers` は
 * **1 ページ要求ごとに所属情報を全件走査**するため、全ページをめくると総走査量が
 * `N × ページ数` になる。現在は全員を 1 回で取り、時給も 1 回で取る。
 *
 * 検証観点:
 *   HRP-201: メンバー一覧の要求は 1 回（人数に関係なく一定）
 *   HRP-202: 時給の要求は 1 回（人数ぶん出ない ＝ 往復が N に比例しない）
 *   HRP-203: 人数を 20 倍にしても要求回数は変わらない
 *   HRP-204: 時給が無いメンバーは rate=null として一覧に残る
 *   HRP-205: 時給はユーザーIDで正しく突き合わされる（並び順に依存しない）
 *   HRP-206: 総件数はチーム全体の人数になる
 *   HRP-207: 一括取得のクエリが実 API の形（teamId・date）で載る
 *   HRP-101: 101 人のチームでページャーが表示される（101 人目へ到達できる）
 *   HRP-208〜212: 適用開始前の時給（CMP-261014-1426）の突き合わせと取得失敗
 */

const mockFetch = vi.fn()

vi.mock('~/composables/useApi', () => ({
  useApi: () => mockFetch,
}))

// eslint-disable-next-line import/first
import {
  MEMBER_PAGE_SIZE,
  shouldShowPaginator,
  useHourlyRateMemberPage,
} from '~/composables/shift/useHourlyRateMemberPage'

function membersUrlCalls(): string[] {
  return mockFetch.mock.calls
    .map(call => String(call[0]))
    .filter(url => url.includes('/members'))
}

function rateUrlCalls(): string[] {
  return mockFetch.mock.calls
    .map(call => String(call[0]))
    .filter(url => url.includes('/hourly-rate'))
}

function upcomingUrlCalls(): string[] {
  return rateUrlCalls().filter(url => url.includes('/hourly-rates/upcoming'))
}

/** BE の `ApiResponse<List<ScopeMemberResponse>>` と同じ形（meta は無い）。 */
function membersResponse(count: number, startId = 1) {
  return {
    data: Array.from({ length: count }, (_, i) => ({
      userId: startId + i,
      displayName: `user${startId + i}`,
      avatarUrl: null,
      roleName: 'MEMBER',
      joinedAt: '2026-01-01T00:00:00',
    })),
  }
}

/** BE の `ApiResponse<List<HourlyRateResponse>>` と同じ形。未設定のユーザーは含まれない。 */
function ratesResponse(userIds: number[]) {
  return {
    data: userIds.map(userId => ({
      id: userId * 10,
      userId,
      teamId: 3,
      hourlyRate: '1200.00',
      effectiveFrom: '2026-04-01',
      createdAt: '2026-04-01T00:00:00',
    })),
  }
}

function respondWith(
  members: ReturnType<typeof membersResponse>,
  rateUserIds: number[] = [],
  upcomingUserIds: number[] = [],
) {
  mockFetch.mockImplementation((url: string) => {
    if (String(url).includes('/members')) return Promise.resolve(members)
    if (String(url).includes('/hourly-rates/upcoming')) return Promise.resolve(ratesResponse(upcomingUserIds))
    if (String(url).includes('/hourly-rate')) return Promise.resolve(ratesResponse(rateUserIds))
    throw new Error(`想定外のリクエスト: ${url}`)
  })
}

describe('useHourlyRateMemberPage.loadAll', () => {
  beforeEach(() => {
    mockFetch.mockReset()
  })

  it('HRP-201/HRP-202: 何人いてもメンバー一覧 1 回・時給 2 回（現在・適用開始前）しか要求しない', async () => {
    respondWith(membersResponse(250), [1, 2, 3])

    const result = await useHourlyRateMemberPage().loadAll('team-alpha', 3, '2026-06-15')

    expect(result.rows).toHaveLength(250)
    // 是正前はページ数ぶん（250 名なら 3 回）メンバー一覧を引いていた
    expect(membersUrlCalls()).toHaveLength(1)
    // 是正前は 1 人 1 リクエスト（250 回）だった
    expect(rateUrlCalls()).toHaveLength(2)
    expect(upcomingUrlCalls()).toHaveLength(1)
  })

  it('HRP-203: 人数を 20 倍にしても要求回数は変わらない（総量が人数に比例しない）', async () => {
    respondWith(membersResponse(50))
    await useHourlyRateMemberPage().loadAll('team-alpha', 3, '2026-06-15')
    const callsForFifty = mockFetch.mock.calls.length

    mockFetch.mockReset()
    respondWith(membersResponse(1000))
    await useHourlyRateMemberPage().loadAll('team-alpha', 3, '2026-06-15')
    const callsForThousand = mockFetch.mock.calls.length

    expect(callsForFifty).toBe(3)
    expect(callsForThousand).toBe(3)
    expect(callsForThousand).toBe(callsForFifty)
  })

  it('HRP-204: 時給が無いメンバーは rate=null として一覧に残る', async () => {
    respondWith(membersResponse(2), [1])

    const result = await useHourlyRateMemberPage().loadAll('team-alpha', 3, '2026-06-15')

    expect(result.rows).toHaveLength(2)
    expect(result.rows[0]!.rate?.hourlyRate).toBe('1200.00')
    expect(result.rows[1]!.rate).toBeNull()
  })

  it('HRP-205: 時給はユーザーIDで突き合わせる（時給側の並び順・欠落に依存しない）', async () => {
    // 時給は 3 人目だけに設定されている。添字で突き合わせる実装だとここで落ちる。
    respondWith(membersResponse(3), [3])

    const result = await useHourlyRateMemberPage().loadAll('team-alpha', 3, '2026-06-15')

    expect(result.rows[0]!.rate).toBeNull()
    expect(result.rows[1]!.rate).toBeNull()
    expect(result.rows[2]!.rate?.userId).toBe(3)
  })

  it('HRP-206: 総件数はチーム全体の人数になる（未設定件数を全体の数として出せる）', async () => {
    respondWith(membersResponse(250), [1])

    const result = await useHourlyRateMemberPage().loadAll('team-alpha', 3, '2026-06-15')

    expect(result.totalElements).toBe(250)
    expect(result.rows.filter(r => r.rate === null)).toHaveLength(249)
  })

  it('HRP-207: 実 API の URL・クエリで要求する', async () => {
    respondWith(membersResponse(1))

    await useHourlyRateMemberPage().loadAll('team-alpha', 3, '2026-06-15')

    expect(membersUrlCalls()[0]).toBe('/api/v1/teams/team-alpha/members/all')
    expect(rateUrlCalls()[0]).toBe('/api/v1/shifts/hourly-rates?teamId=3&date=2026-06-15')
  })

  it('HRP-208: 適用開始前の時給は、同じ teamId と基準日で要求する', async () => {
    respondWith(membersResponse(1))

    await useHourlyRateMemberPage().loadAll('team-alpha', 3, '2026-06-15')

    expect(upcomingUrlCalls()).toEqual(['/api/v1/shifts/hourly-rates/upcoming?teamId=3&date=2026-06-15'])
  })

  it('HRP-209: 現在の時給が無い人にだけ upcoming を付ける（現在と未来の両方がある人は現在だけ）', async () => {
    respondWith(membersResponse(3), [1], [1, 2])

    const result = await useHourlyRateMemberPage().loadAll('team-alpha', 3, '2026-06-15')

    expect(result.rows[0]!.rate?.userId).toBe(1)
    expect(result.rows[0]!.upcoming).toBeNull()
    expect(result.rows[1]!.rate).toBeNull()
    expect(result.rows[1]!.upcoming?.userId).toBe(2)
    expect(result.rows[2]!.rate).toBeNull()
    expect(result.rows[2]!.upcoming).toBeNull()
  })

  it('HRP-210: 101 人目の適用開始前の時給も突き合わせる', async () => {
    respondWith(membersResponse(101), [], [101])

    const result = await useHourlyRateMemberPage().loadAll('team-alpha', 3, '2026-06-15')

    expect(result.rows[100]!.upcoming?.userId).toBe(101)
    expect(mockFetch).toHaveBeenCalledTimes(3)
  })

  it.each(['/members', '/hourly-rates?', '/hourly-rates/upcoming'])(
    'HRP-211: %s の取得が失敗したら全体を失敗にする（欠けた一覧を返さない）',
    async (failing) => {
      mockFetch.mockImplementation((url: string) => {
        if (String(url).includes(failing)) return Promise.reject(new Error('boom'))
        if (String(url).includes('/members')) return Promise.resolve(membersResponse(1))
        return Promise.resolve(ratesResponse([]))
      })

      await expect(useHourlyRateMemberPage().loadAll('team-alpha', 3, '2026-06-15')).rejects.toThrow('boom')
    },
  )

  it('HRP-101: 101 人のチームでページャーが表示される（101 人目へ到達できる）', async () => {
    respondWith(membersResponse(101))

    const result = await useHourlyRateMemberPage().loadAll('team-alpha', 3, '2026-06-15')

    // 全員が手元にあるので、ページャーは取得済み配列の切り出しに使うだけ
    expect(result.rows).toHaveLength(101)
    expect(result.totalElements).toBe(101)
    expect(shouldShowPaginator(result.totalElements)).toBe(true)
  })

  it('HRP-102: ちょうど 100 人ならページャーは出さない（境界）', async () => {
    respondWith(membersResponse(100))

    const result = await useHourlyRateMemberPage().loadAll('team-alpha', 3, '2026-06-15')

    expect(result.totalElements).toBe(100)
    expect(shouldShowPaginator(result.totalElements)).toBe(false)
  })
})

describe('shouldShowPaginator', () => {
  it('HRP-103: 1 ページに収まらない件数でのみ true', () => {
    expect(shouldShowPaginator(0)).toBe(false)
    expect(shouldShowPaginator(MEMBER_PAGE_SIZE)).toBe(false)
    expect(shouldShowPaginator(MEMBER_PAGE_SIZE + 1)).toBe(true)
    expect(shouldShowPaginator(5000)).toBe(true)
  })
})

describe('CMP-261014-1426 複数の取得が失敗したときに投げるエラー', () => {
  const PATHS = ['/members', '/hourly-rates?', '/hourly-rates/upcoming'] as const
  const httpError = (statusCode: number, code?: string) =>
    Object.assign(new Error(String(statusCode)), { statusCode, data: { error: { code } } })

  beforeEach(() => {
    mockFetch.mockReset()
  })

  /** 3 本の応答を保留し、テストが決めた順に確定させる。 */
  function deferAll() {
    const settle = new Map<string, { resolve: () => void, reject: (error: unknown) => void }>()
    mockFetch.mockImplementation((url: string) => new Promise((resolve, reject) => {
      const path = PATHS.find(p => String(url).includes(p))!
      const body = path === '/members' ? membersResponse(1) : ratesResponse([])
      settle.set(path, { resolve: () => resolve(body), reject })
    }))
    return settle
  }
  const tick = () => new Promise(resolve => setTimeout(resolve, 0))

  /** 1 本目 → 2 本目の順に失敗させ、残りは成功させて、loadAll が投げたエラーを返す。 */
  async function failInOrder(first: [string, unknown], second: [string, unknown]) {
    const settle = deferAll()
    const thrown = useHourlyRateMemberPage().loadAll('team-alpha', 3, '2026-06-15')
      .then(() => { throw new Error('成功してはならない') }, (error: unknown) => error)
    await tick()
    settle.get(first[0])!.reject(first[1])
    await tick()
    settle.get(second[0])!.reject(second[1])
    await tick()
    for (const path of PATHS) settle.get(path)!.resolve()
    return thrown
  }

  const pairs = PATHS.flatMap(a => PATHS.filter(b => b !== a).map(b => [a, b] as const))

  describe.each([403, 404])('%s', (status) => {
    it.each(pairs)('HRP-212: %s が先に 500、%s が後から拒否なら、拒否を投げる', async (serverPath, deniedPath) => {
      const denied = httpError(status)
      expect(await failInOrder([serverPath, httpError(500)], [deniedPath, denied])).toBe(denied)
    })

    it.each(pairs)('HRP-213: %s が先に拒否、%s が後から 500 なら、拒否を投げる', async (deniedPath, serverPath) => {
      const denied = httpError(status)
      expect(await failInOrder([deniedPath, denied], [serverPath, httpError(500)])).toBe(denied)
    })
  })

  it('HRP-214: 拒否が無ければ最初に失敗したものを投げる（閉鎖の 403 は優先しない）', async () => {
    const server = httpError(500)
    expect(await failInOrder(
      ['/hourly-rates/upcoming', server],
      ['/members', httpError(403, 'FEATURE_GATE_001')],
    )).toBe(server)
  })

  it('HRP-215: 3 本がどの順で成功しても一覧を返す', async () => {
    const settle = deferAll()
    const result = useHourlyRateMemberPage().loadAll('team-alpha', 3, '2026-06-15')
    await tick()
    for (const path of [...PATHS].reverse()) settle.get(path)!.resolve()
    expect((await result).rows).toHaveLength(1)
  })
})
