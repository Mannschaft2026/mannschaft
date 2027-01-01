/**
 * F08.10 入口①: 大会対戦表ページ（fixtures.vue）のグルーピング／記録主体突合の純粋ロジック。
 * UI 非依存の純関数として切り出し、ユニットテストで挙動を直接検証する。
 */
import type { TournamentMatch } from '~/types/tournament'
import type { HomeAway } from '~/types/match'

/** participantId → 参加チーム情報（チーム名／数値 teamId）。 */
export interface ParticipantInfo {
  teamId: number
  displayName: string
}

/** 会場・日付でまとめた fixture グループ（T はログイン後の TournamentMatch・公開ページの試合など）。 */
export interface FixtureGroup<T = TournamentMatch> {
  /** グループキー（会場+日付）。 */
  key: string
  venue: string | null
  /** グループ代表日時（最初の fixture の予定日時・ISO 文字列）。 */
  date: string | null
  fixtures: T[]
}

/** 記録主体の決定結果（home/away participant.teamId と自チーム集合の突合結果）。 */
export interface RecordTarget {
  selfParticipantId: number
  selfTeamId: number
  homeAway: HomeAway
  opponentParticipantId: number | undefined
}

/**
 * fixture 群を「会場+日付（日単位）」でまとめる。
 * 会場/日付が無い fixture は「未定」グループとして末尾に回す。
 * 日付つきグループは日付昇順、未定は最後。
 */
export function groupFixtures(fixtures: TournamentMatch[]): FixtureGroup[] {
  return groupFixturesBy(fixtures, fx => fx.info?.venue, fx => fx.info?.scheduledDatetime)
}

/**
 * {@link groupFixtures} の本体。会場・日時の取り出し方を受け取り、ログイン後と公開ページの試合の型の違いを吸収する
 * （CMP-261216-1827 で公開ページと共用するために切り出した。並べ方・まとめ方は変えていない）。
 *
 * @param dayKeyOf 日時から「日」のキーを作る。既定は文字列の先頭 10 文字（ログイン後の FixtureResponse は
 *   ユーザーのオフセット付きで返るのでそのまま暦日になる）。公開 DTO の日時は UTC の瞬間なので、表示のタイムゾーンでの
 *   日付をキーにする関数を渡す（UTC の日付で切ると日本時間 0〜9 時の試合が前日のまとまりに入る）。
 */
export function groupFixturesBy<T>(
  fixtures: T[],
  venueOf: (fx: T) => string | null | undefined,
  dateOf: (fx: T) => string | null | undefined,
  dayKeyOf: (date: string) => string = date => date.slice(0, 10),
): FixtureGroup<T>[] {
  const groups = new Map<string, FixtureGroup<T>>()
  for (const fx of fixtures) {
    const rawVenue = venueOf(fx)
    const venue = rawVenue?.trim() ? rawVenue : null
    const date = dateOf(fx) ?? null
    // 日付は「日」単位でまとめる（時刻違いは同一グループに集約）。
    const dayKey = date ? dayKeyOf(date) : null
    const key = `${venue ?? '__novenue__'}__${dayKey ?? '__nodate__'}`
    const existing = groups.get(key)
    if (existing) {
      existing.fixtures.push(fx)
    } else {
      groups.set(key, { key, venue, date, fixtures: [fx] })
    }
  }
  return [...groups.values()].sort((g1, g2) => {
    const u1 = g1.venue == null && g1.date == null ? 1 : 0
    const u2 = g2.venue == null && g2.date == null ? 1 : 0
    if (u1 !== u2) return u1 - u2
    return (g1.date ?? '').localeCompare(g2.date ?? '')
  })
}

/**
 * home/away participant.teamId と自チーム集合を突合し、記録主体を決める。
 * home 一致を優先する（05 §H.1.2 home participant=HOME 固定）。一致ゼロなら null。
 */
export function resolveRecordTarget(
  fx: TournamentMatch,
  pMap: Map<number, ParticipantInfo>,
  ownTeamIds: Set<number>,
): RecordTarget | null {
  const homePid = fx.participants?.homeParticipantId
  const awayPid = fx.participants?.awayParticipantId
  const homeTeamId = homePid != null ? pMap.get(homePid)?.teamId : undefined
  const awayTeamId = awayPid != null ? pMap.get(awayPid)?.teamId : undefined

  if (homeTeamId != null && ownTeamIds.has(homeTeamId)) {
    return {
      selfParticipantId: homePid as number,
      selfTeamId: homeTeamId,
      homeAway: 'HOME',
      opponentParticipantId: awayPid,
    }
  }
  if (awayTeamId != null && ownTeamIds.has(awayTeamId)) {
    return {
      selfParticipantId: awayPid as number,
      selfTeamId: awayTeamId,
      homeAway: 'AWAY',
      opponentParticipantId: homePid,
    }
  }
  return null
}
