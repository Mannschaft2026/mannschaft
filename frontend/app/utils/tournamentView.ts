/**
 * F08.7 大会の表（順位表・節ごとの結果・トーナメント表）の表示モデルと、DTO からの写像（純関数）。
 *
 * ログイン後の大会画面（共有 DTO）と公開ページ（公開専用 DTO `tournament.dto.publicview`）は型が違うため、
 * components/tournament/ の共通部品は表示に要る最小の形（本ファイルの *View）で受ける（CMP-261216-1827）。
 * ログイン後の写像は従来の表示（名前・順位 null は「-」、数値 null は 0）を保ち、公開ページの写像は
 * 名前・数値 null を null のまま渡して「—」で出す（AC-19）。
 */
import type {
  PublicFixture,
  PublicMatchday,
  PublicMatrix,
  PublicStanding,
  PublicTeamRef,
  TournamentStanding,
} from '~/types/tournament'
import { getLoadErrorHttpStatus } from '~/utils/loadError'
import { groupFixturesBy } from '~/utils/tournamentFixtures'
import type { MatrixGridSource } from '~/utils/tournamentStandings'

/** 値が無いことを示す記号（公開ページの名前・日付・数値の欠け）。 */
export const EMPTY_MARK = '—'

// ──────────────────────────────────────────────────
// 順位表
// ──────────────────────────────────────────────────

export interface StandingRowView {
  key: string | number
  rank: number | null
  teamName: string | null
  /** チーム名のリンク先（公開チームだけ）。無ければ名前だけ出す。 */
  teamHref?: string | null
  played: number | null
  wins: number | null
  draws: number | null
  losses: number | null
  scoreDifference: number | null
  setsWon: number | null
  setsLost: number | null
  points: number | null
  /** 直近フォーム（例 "WWLDW"）。 */
  form: string | null
}

/** ログイン後の順位表（共有 DTO）。従来どおり数値 null は 0 で出す。 */
export function standingRowsFromLegacy(rows: TournamentStanding[]): StandingRowView[] {
  return rows.map((s, i) => ({
    key: s.id ?? i,
    rank: s.team?.rank ?? null,
    teamName: s.team?.teamName ?? null,
    played: s.record?.played ?? 0,
    wins: s.record?.wins ?? 0,
    draws: s.record?.draws ?? 0,
    losses: s.record?.losses ?? 0,
    scoreDifference: s.score?.scoreDifference ?? 0,
    setsWon: s.score?.setsWon ?? 0,
    setsLost: s.score?.setsLost ?? 0,
    points: s.score?.points ?? 0,
    form: s.form ?? null,
  }))
}

/** 公開チームのページへのリンク（slug は公開チームのときだけ BE が返す。D-3）。 */
export function publicTeamHref(slug: string | null | undefined): string | null {
  return slug ? `/public/teams/${encodeURIComponent(slug)}` : null
}

/** 公開ページの順位表（公開専用 DTO）。null は null のまま（表示は「—」）。 */
export function standingRowsFromPublic(rows: PublicStanding[]): StandingRowView[] {
  return rows.map((s, i) => ({
    key: s.team?.participantId ?? `row-${i}`,
    rank: s.rank ?? null,
    teamName: s.team?.displayName ?? null,
    teamHref: publicTeamHref(s.team?.teamSlug),
    played: s.played ?? null,
    wins: s.wins ?? null,
    draws: s.draws ?? null,
    losses: s.losses ?? null,
    scoreDifference: s.scoreDifference ?? null,
    setsWon: s.setsWon ?? null,
    setsLost: s.setsLost ?? null,
    points: s.points ?? null,
    form: s.form ?? null,
  }))
}

// ──────────────────────────────────────────────────
// マトリクス
// ──────────────────────────────────────────────────

/** 公開ページのマトリクスをグリッド化の入力へ（参加 ID の無い枠は捨てる。名前 null は null のまま）。 */
export function matrixSourceFromPublic(matrix: PublicMatrix | null | undefined): MatrixGridSource {
  const participants = (matrix?.participants ?? [])
    .filter((p): p is PublicTeamRef & { participantId: number } => p?.participantId != null)
    .map(p => ({ participantId: p.participantId, teamName: p.displayName ?? null }))
  const cells: MatrixGridSource['cells'] = {}
  for (const [key, c] of Object.entries(matrix?.cells ?? {})) {
    cells[key] = { matchId: c.matchId ?? null, homeScore: c.homeScore ?? null, awayScore: c.awayScore ?? null, result: c.result ?? '' }
  }
  return { participants, cells }
}

// ──────────────────────────────────────────────────
// 節ごとの結果
// ──────────────────────────────────────────────────

export interface FixtureRowView {
  id: number | string
  homeName: string
  homeHref?: string | null
  awayName: string
  awayHref?: string | null
  homeScore: number | null
  awayScore: number | null
  /** 試合の状態（SCHEDULED / IN_PROGRESS / COMPLETED / POSTPONED / CANCELLED）。 */
  status: string | null
}

export interface FixtureGroupView {
  key: string
  venue: string | null
  date: string | null
  fixtures: FixtureRowView[]
}

export interface MatchdayView {
  key: string | number
  title: string
  subtitle?: string | null
  groups: FixtureGroupView[]
}

export interface PublicFixtureLabels {
  /** 枠にチームが入っていない（BYE・未確定）ときの表示。 */
  tbd: string
  /** 節の名前が無いときの見出し（節の番号から作る）。 */
  round: (n: number) => string
  /**
   * 試合の日時（UTC の瞬間）から、表示のタイムゾーンでの「日」のキーを作る（会場・日付でまとめるとき用）。
   * 省略時は文字列の先頭 10 文字（UTC の日付）。
   */
  dayKey?: (iso: string) => string
}

/** 枠の表示名: 枠が空（BYE・未確定）は未定、チームはいるが名前を解決できない（D-3）は「—」。 */
export function publicSlotName(team: PublicTeamRef | null | undefined, tbd: string): string {
  if (!team) return tbd
  const name = team.displayName?.trim()
  return name || EMPTY_MARK
}

function publicFixtureRow(f: PublicFixture, index: number, labels: PublicFixtureLabels): FixtureRowView {
  return {
    id: f.id ?? `fx-${index}`,
    homeName: publicSlotName(f.home, labels.tbd),
    homeHref: publicTeamHref(f.home?.teamSlug),
    awayName: publicSlotName(f.away, labels.tbd),
    awayHref: publicTeamHref(f.away?.teamSlug),
    homeScore: f.homeScore ?? null,
    awayScore: f.awayScore ?? null,
    status: f.status ?? null,
  }
}

function matchdayTitle(md: PublicMatchday, labels: PublicFixtureLabels): string {
  const name = md.name?.trim()
  if (name) return name
  return md.matchdayNumber != null ? labels.round(md.matchdayNumber) : EMPTY_MARK
}

/** 公開ページの節ごとの結果（節の順は BE の節番号順のまま。節の中は会場・日付でまとめる）。 */
export function matchdayViewsFromPublic(matchdays: PublicMatchday[], labels: PublicFixtureLabels): MatchdayView[] {
  return matchdays.map((md, mi) => ({
    key: md.id ?? `md-${mi}`,
    title: matchdayTitle(md, labels),
    groups: groupFixturesBy(md.matches ?? [], f => f.venue, f => f.scheduledDatetime, labels.dayKey).map(g => ({
      key: g.key,
      venue: g.venue,
      date: g.date,
      fixtures: g.fixtures.map((f, fi) => publicFixtureRow(f, fi, labels)),
    })),
  }))
}

// ──────────────────────────────────────────────────
// トーナメント表
// ──────────────────────────────────────────────────

export interface BracketMatchView {
  id: number | string
  homeName: string
  awayName: string
  homeScore: number | null
  awayScore: number | null
  homeWon: boolean
  awayWon: boolean
  status: string | null
}

export interface BracketRoundView {
  key: string | number
  title: string
  matches: BracketMatchView[]
}

/** 勝敗が決まったことを示す結果（不戦勝は点数が無くても勝敗が決まっている）。 */
const DECIDED_RESULTS: ReadonlySet<string> = new Set(['HOME_WIN', 'AWAY_WIN', 'FORFEIT_HOME_WIN', 'FORFEIT_AWAY_WIN'])

/**
 * 試合に勝敗の結果（点数か、勝敗の決まった result）があるか。トーナメント表で勝者を太字にしてよいかの判定に使う。
 *
 * BYE（相手のいない枠）は試合をしていないので「勝ち」ではない。BE の生成は result=BYE を入れるだけで winner を入れないが、
 * 実機検証の seed などで BYE に勝ち上がる側の winnerParticipantId が入っていることがあり、winnerParticipantId だけで太字に
 * すると相手が未定・非公開の枠の側が勝ちに見えた（CMP-261216-1827 アリシゼーション）。点数の無い未戦の試合も同じ。
 */
export function hasDecidedResult(f: Pick<PublicFixture, 'homeScore' | 'awayScore' | 'result'>): boolean {
  if (f.result != null && DECIDED_RESULTS.has(f.result)) return true
  if (f.result === 'BYE') return false
  return f.homeScore != null && f.awayScore != null
}

/** 部門の試合に、勝者の行き先（nextMatchId）で結ばれた試合があるか（トーナメント表の部門か）。 */
export function hasLinkedFixtures(matchdays: PublicMatchday[]): boolean {
  return matchdays.some(md => (md.matches ?? []).some(f => f.nextMatchId != null))
}

/**
 * 部門の節ごとの結果からトーナメント表（回戦ごとの列）を作る。部門の全節・全試合を節番号順・試合番号順に並べる。
 *
 * トーナメントの試合は勝者の行き先（nextMatchId）で結ばれる（BE `FixtureService#generateKnockoutBracket`）。
 * どの部門をトーナメント表で出すかは呼び出し側が決める（KNOCKOUT の部門、GROUP_KNOCKOUT は {@link hasLinkedFixtures} の部門）。
 * 公開のトーナメント表 API は大会の全部門の試合を返すので、部門タブごとの表は節ごとの結果から組む
 * （同じ公開専用 DTO・同じ並び。初期表示の API 呼び出しを増やさない。AC-26）。
 */
export function bracketRoundsFromPublic(
  matchdays: PublicMatchday[],
  opts: PublicFixtureLabels,
): BracketRoundView[] {
  const order = (md: PublicMatchday) => md.matchdayNumber ?? Number.MAX_SAFE_INTEGER
  const sorted = [...matchdays].sort((a, b) => order(a) - order(b))
  return sorted
    .map((md, mi) => {
      const matches = (md.matches ?? [])
        .slice()
        .sort((a, b) => (a.matchNumber ?? 0) - (b.matchNumber ?? 0))
        .map((f, fi): BracketMatchView => {
          const winner = hasDecidedResult(f) ? f.winnerParticipantId : null
          return {
            id: f.id ?? `bm-${mi}-${fi}`,
            homeName: publicSlotName(f.home, opts.tbd),
            awayName: publicSlotName(f.away, opts.tbd),
            homeScore: f.homeScore ?? null,
            awayScore: f.awayScore ?? null,
            homeWon: winner != null && f.home?.participantId === winner,
            awayWon: winner != null && f.away?.participantId === winner,
            status: f.status ?? null,
          }
        })
      return { key: md.id ?? `round-${mi}`, title: matchdayTitle(md, opts), matches }
    })
    .filter(r => r.matches.length > 0)
}

// ──────────────────────────────────────────────────
// 公開ページの取得失敗の扱い
// ──────────────────────────────────────────────────

/**
 * 公開の大会ページで、取得失敗をページ全体のエラー（HTTP ステータス）にするかを決める。
 *
 * 404（非公開・解決できない slug・別組織の ID・存在しない ID。BE は PUBLIC_001 などで一律 404）は 404、
 * 429 は既存の公開ページと同じく 429 にする。それ以外（5xx・通信失敗）は null を返し、ページは 404 にせず
 * 再試行ボタン付きのエラーを出す（AC-20。公開組織ページの「429 以外を全部 404」は写さない）。
 */
export function publicTournamentFatalStatus(error: unknown): 404 | 429 | null {
  const status = getLoadErrorHttpStatus(error)
  if (status === 404) return 404
  if (status === 429) return 429
  return null
}

/** 暦日（YYYY-MM-DD）の期間の表示。片方だけならその日、両方無ければ「—」。 */
export function calendarPeriodText(
  start: string | null | undefined,
  end: string | null | undefined,
  fmt: { range: (a: string, b: string) => string, day: (d: string) => string },
): string {
  if (start && end) return fmt.range(start, end) || EMPTY_MARK
  const one = start ?? end
  return one ? (fmt.day(one) || EMPTY_MARK) : EMPTY_MARK
}
