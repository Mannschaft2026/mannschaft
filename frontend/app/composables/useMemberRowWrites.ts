/**
 * メンバー 1 人（メンバー一覧の 1 行）への書き込み（ロール変更・除名・予定の色・権限グループの割当）の状態を、
 * 画面とダイアログで共有する（陣 A4-7 T8a。CMP-261217-2355）。
 *
 * 不変条件:
 * - 同じ行への書き込みは同時に 1 つまで。どの書き込みも `beginMemberRowWrite` を通して始める。
 * - 行が変わった（成功・結果が分からない）書き込みは番号を残す。一覧は、その番号より後に始めた取得を反映するまで
 *   行を古いとみなす。
 */
const writing = shallowReactive(new Set<string>())
const writtenAt = shallowReactive(new Map<string, number>())
const subscribers = new Set<(key: string) => void>()
let tick = 0

/** 一覧のスコープ（チーム・組織の slug）。 */
export const memberRowScope = (scopeType: 'team' | 'organization', slug: string) => `${scopeType}:${slug}:`
export const memberRowKey = (scopeType: 'team' | 'organization', slug: string, userId: number) =>
  `${memberRowScope(scopeType, slug)}${userId}`

export const isMemberRowWriting = (key: string): boolean => writing.has(key)
/** いまの番号。取得を始める前に控え、反映した取得がどの書き込みより後かを比べる。 */
export const memberRowTick = (): number => tick
/** スコープの中で、`since` より後に書き換えられた行の利用者。 */
export function memberRowsWrittenSince(scope: string, since: number): number[] {
  return [...writtenAt]
    .filter(([key, at]) => at > since && key.startsWith(scope))
    .map(([key]) => Number(key.slice(scope.length)))
}
/** 行を書き換えた（書き込みの中で分かるとき以外に、古いと分かった場合にも使う）。 */
export function markMemberRowWritten(key: string): void {
  writtenAt.set(key, ++tick)
}

/**
 * 行の書き込みを始める。進行中なら null。返す関数で終える。`changed` は行が変わったか（結果が分からない場合を含む）。
 * `notify` は、行を表示している一覧に取り直させる（一覧自身の書き込みは自分で取り直すので立てない）。
 */
export function beginMemberRowWrite(key: string): ((changed: boolean, notify?: boolean) => void) | null {
  if (writing.has(key)) return null
  writing.add(key)
  let done = false
  return (changed, notify = false) => {
    if (done) return
    done = true
    if (changed) markMemberRowWritten(key)
    writing.delete(key)
    if (changed && notify) for (const subscriber of [...subscribers]) subscriber(key)
  }
}

/** 一覧の外の書き込みで行が変わったことを受け取る。 */
export function subscribeMemberRowWrites(subscriber: (key: string) => void): void {
  subscribers.add(subscriber)
  onScopeDispose(() => subscribers.delete(subscriber))
}

export function resetMemberRowWrites(): void {
  writing.clear()
  writtenAt.clear()
  subscribers.clear()
  tick = 0
}
