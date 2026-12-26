/**
 * メンバー 1 人（スコープ種別・スコープ・利用者）への書き込み（ロール変更・除名・予定の色・権限グループの割当）の
 * 状態を置く、モジュール共有の唯一のストア（陣 A4-7 T8a。CMP-261217-2355）。メンバー一覧・割当ダイアログ・
 * 管理画面の、メンバーに書き込むすべての経路がここを通す。
 *
 * 不変条件:
 * - 同じ行への書き込みは、画面をまたいで同時に 1 つまで。どの書き込みも `beginMemberRowWrite` で始める。
 * - 行が変わった（成功・結果が分からない）書き込みは番号を残す。一覧は、その番号より後に始めた取得を反映するまで
 *   行を古いとみなして取り直す。通知は画面の実体へのコールバックではなく、このストアの監視で受ける（書き込んだ
 *   画面が破棄された後や、後から開いた一覧にも届く）。
 *
 * スコープは画面によって slug と数値 ID のどちらで持つかが違うので、分かる識別子をすべて渡す。1 つでも一致すれば
 * 同じ行とみなす。
 */
export type MemberScopeIds = readonly (string | number | null | undefined)[]
export interface MemberRow {
  readonly scopeType: 'team' | 'organization'
  readonly scopeIds: MemberScopeIds
  readonly userId: number
}

const writing = shallowReactive(new Set<string>())
const writtenAt = shallowReactive(new Map<string, number>())
let tick = 0

function scopePrefixes(scopeType: MemberRow['scopeType'], scopeIds: MemberScopeIds): string[] {
  return scopeIds.filter(id => id !== null && id !== undefined && id !== '').map(id => `${scopeType}:${id}:`)
}
const rowKeys = (row: MemberRow) => scopePrefixes(row.scopeType, row.scopeIds).map(prefix => `${prefix}${row.userId}`)

export const isMemberRowWriting = (row: MemberRow): boolean => rowKeys(row).some(key => writing.has(key))
/** いまの番号。取得を始める前に控え、反映した取得がどの書き込みより後かを比べる。 */
export const memberRowTick = (): number => tick
/** スコープの中で、`since` より後に書き換えられた行の利用者と、その書き込みの番号の最大（無ければ 0）。 */
export function memberRowsWrittenSince(
  scopeType: MemberRow['scopeType'],
  scopeIds: MemberScopeIds,
  since: number,
): { userIds: Set<number>, latest: number } {
  const prefixes = scopePrefixes(scopeType, scopeIds)
  const userIds = new Set<number>()
  let latest = 0
  for (const [key, at] of writtenAt) {
    const prefix = prefixes.find(candidate => key.startsWith(candidate))
    if (!prefix || at <= since) continue
    userIds.add(Number(key.slice(prefix.length)))
    latest = Math.max(latest, at)
  }
  return { userIds, latest }
}

/** 行の書き込みを始める。進行中なら null。返す関数で終える。`changed` は行が変わったか（結果が分からない場合を含む）。 */
export function beginMemberRowWrite(row: MemberRow): ((changed: boolean) => void) | null {
  if (isMemberRowWriting(row)) return null
  const keys = rowKeys(row)
  for (const key of keys) writing.add(key)
  let done = false
  return (changed) => {
    if (done) return
    done = true
    // 印を先に付ける（書き込み中でなくなった行が、古くないように見える瞬間を作らない）。
    if (changed) {
      tick++
      for (const key of keys) writtenAt.set(key, tick)
    }
    for (const key of keys) writing.delete(key)
  }
}

export function resetMemberRowWrites(): void {
  writing.clear()
  writtenAt.clear()
  tick = 0
}
