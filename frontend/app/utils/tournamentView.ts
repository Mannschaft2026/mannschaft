/**
 * F08.7 大会の表（順位表・節ごとの結果・トーナメント表）の表示モデルと、DTO からの写像（純関数）。
 *
 * ログイン後の大会画面（共有 DTO）と公開ページ（公開専用 DTO `tournament.dto.publicview`）は型が違うため、
 * components/tournament/ の共通部品は表示に要る最小の形（本ファイルの *View）で受ける（CMP-261216-1827）。
 * ログイン後の写像は従来の表示（名前・順位 null は「-」、数値 null は 0）を保ち、公開ページの写像は
 * 数値 null を null のまま渡して「—」で出す（AC-19）。
 *
 * 公開ページのチーム名が null（BE `PublicTournamentQueryService#resolveTeams` が名前を出さない: 参加登録の表示名が無く、
 * チームが主催組織に ACTIVE 加盟していない〔非加盟・離脱・申請中〕・アーカイブ済み・削除済み、または参加行が無い）のときは
 * 「—」ではなく中立な語（{@link PublicFixtureLabels.hiddenTeam}。「非表示のチーム」）で出す。「—」は値の欠け・対戦表の対角と
 * 見分けがつかないため（CMP-261216-1827 確認アリシゼーション B）。加盟中の非公開チームは名前が出るので「非公開」とは呼ばない。
 * 名前・参加 ID は出さない。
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

/** 名前（空白だけは無いものとみなす）。無ければ null。 */
function nameOf(team: PublicTeamRef | null | undefined): string | null {
  return team?.displayName?.trim() || null
}

/**
 * 公開ページの順位表（公開専用 DTO）。数値の null は null のまま（表示は「—」）。
 * チーム名を解決できない行は `hiddenTeam`（「非表示のチーム」）。省略時は null のまま。
 */
export function standingRowsFromPublic(rows: PublicStanding[], hiddenTeam?: string): StandingRowView[] {
  return rows.map((s, i) => ({
    key: s.team?.participantId ?? `row-${i}`,
    rank: s.rank ?? null,
    teamName: nameOf(s.team) ?? hiddenTeam ?? null,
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

/**
 * 公開ページのマトリクスをグリッド化の入力へ（参加 ID の無い枠は捨てる）。
 * チーム名を解決できない枠は `hiddenTeam`（「非表示のチーム」）。省略時は null のまま。
 */
export function matrixSourceFromPublic(matrix: PublicMatrix | null | undefined, hiddenTeam?: string): MatrixGridSource {
  const participants = (matrix?.participants ?? [])
    .filter((p): p is PublicTeamRef & { participantId: number } => p?.participantId != null)
    .map(p => ({ participantId: p.participantId, teamName: nameOf(p) ?? hiddenTeam ?? null }))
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
  /** 不戦勝（result=BYE。相手のいない枠）。札の状態は「不戦勝」と出す。 */
  bye?: boolean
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
  /** 枠にチームが入っていない（勝ち上がり待ちなどで未確定）ときの表示。 */
  tbd: string
  /** 不戦勝（BYE）の試合で、相手のいない側の枠の表示（「相手なし」）。 */
  noOpponent: string
  /** チームはいるが名前を解決できない（BE が displayName を null にする）ときの表示（「非表示のチーム」）。 */
  hiddenTeam: string
  /** 節の名前が無いときの見出し（節の番号から作る）。 */
  round: (n: number) => string
  /**
   * 試合の日時（UTC の瞬間）から、表示のタイムゾーンでの「日」のキーを作る（会場・日付でまとめるとき用）。
   * 省略時は文字列の先頭 10 文字（UTC の日付）。
   */
  dayKey?: (iso: string) => string
}

/**
 * 枠の表示名: 枠が空（未確定）は未定、チームはいるが名前を解決できない（D-3）は「非表示のチーム」。
 * 名前・参加 ID は出さない。
 */
export function publicSlotName(
  team: PublicTeamRef | null | undefined,
  labels: Pick<PublicFixtureLabels, 'tbd' | 'hiddenTeam'>,
): string {
  if (!team) return labels.tbd
  return nameOf(team) ?? labels.hiddenTeam
}

/** 不戦勝（BYE）の試合か。BE の生成も実機の seed も result=BYE で、片方の枠が空（DDL の備考）。 */
export function isByeFixture(f: Pick<PublicFixture, 'result'>): boolean {
  return f.result === 'BYE'
}

/**
 * 不戦勝で勝ち上がる側。チームのいる側（片方だけ空の枠）で決める。勝者 ID は BE の生成では入らず seed では入るので、
 * 勝者 ID に頼らずどちらの形でも同じ側に印が付くようにする。両方空・両方いるときは勝者 ID の側、それも無ければ null。
 */
function byeSideOf(f: PublicFixture): 'home' | 'away' | null {
  if (!isByeFixture(f)) return null
  if (f.home && !f.away) return 'home'
  if (f.away && !f.home) return 'away'
  const w = f.winnerParticipantId
  if (w != null && f.home?.participantId === w) return 'home'
  if (w != null && f.away?.participantId === w) return 'away'
  return null
}

/** 試合の枠の表示名。不戦勝の試合の空の枠は「相手なし」（勝ち上がり待ちの「未定」と分ける）。 */
function fixtureSlotName(f: PublicFixture, side: 'home' | 'away', labels: PublicFixtureLabels): string {
  const team = side === 'home' ? f.home : f.away
  if (!team && isByeFixture(f)) return labels.noOpponent
  return publicSlotName(team, labels)
}

function publicFixtureRow(f: PublicFixture, index: number, labels: PublicFixtureLabels): FixtureRowView {
  return {
    id: f.id ?? `fx-${index}`,
    homeName: fixtureSlotName(f, 'home', labels),
    homeHref: publicTeamHref(f.home?.teamSlug),
    awayName: fixtureSlotName(f, 'away', labels),
    awayHref: publicTeamHref(f.away?.teamSlug),
    homeScore: f.homeScore ?? null,
    awayScore: f.awayScore ?? null,
    status: f.status ?? null,
    bye: isByeFixture(f),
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
  /** 不戦勝で勝ち上がる側（点数の位置に「不戦勝」の印を出す。太字にはしない）。BYE でなければ null。 */
  byeSide?: 'home' | 'away' | null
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
 * BYE で勝ち上がる側は太字ではなく「不戦勝」の印で示す（{@link BracketMatchView.byeSide}。確認アリシゼーション A）。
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
            homeName: fixtureSlotName(f, 'home', opts),
            awayName: fixtureSlotName(f, 'away', opts),
            homeScore: f.homeScore ?? null,
            awayScore: f.awayScore ?? null,
            homeWon: winner != null && f.home?.participantId === winner,
            awayWon: winner != null && f.away?.participantId === winner,
            status: f.status ?? null,
            byeSide: byeSideOf(f),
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
