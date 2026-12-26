/**
 * メンバー 1 人（スコープ種別・スコープ・利用者）への書き込み（ロール変更・除名・予定の色・権限グループの割当）の
 * 状態を置く、モジュール共有の唯一のストア（陣 A4-7 T8a。CMP-261217-2355）。メンバー一覧・割当ダイアログ・
 * 管理画面の、メンバーに書き込むすべての経路がここを通す。
 *
 * 不変条件:
 * - 排他は画面をまたいで、どちらを先に始めても対称にする。組み合わせは `CONFLICTS` の表だけで決め、取得口は
 *   `acquire` の 1 つ。拒否するときは、呼び出し側が理由（`memberWriteBusy`）を利用者に知らせる。
 * - 排他は応答を待っている間だけ持つ。結果が分からない書き込みは応答待ちではないので排他を解き、行を古い印にして、
 *   一覧が取り直すまでその行の操作を止める（`sweep` は、待つ一覧が無くなれば印を回収する。解く者のいない排他は残さない）。
 * - 行が変わった（成功・結果が分からない）書き込みは番号を残す。一覧は、その番号より後に始めた取得を反映するまで
 *   行を古いとみなして取り直す。通知は画面の実体へのコールバックではなく、このストアの監視で受ける（書き込んだ
 *   画面が破棄された後や、後から開いた一覧にも届く）。
 * - どの行が変わるか分からない書き込み（権限グループの削除・更新。`writeResync`）は `beginMemberScopeWrite` で始め、
 *   そのスコープの全行を同じ扱い（応答待ちの間は互いに排他・完了後は取り直すまで古い）にする。
 *
 * スコープは画面によって slug と数値 ID のどちらで持つかが違うので、分かる識別子をすべて渡す。1 つでも一致すれば
 * 同じ行とみなす。
 */
import { isClientRuntime } from '~/utils/isClientRuntime'

export type MemberScopeIds = readonly (string | number | null | undefined)[]
export interface MemberRow {
  readonly scopeType: 'team' | 'organization'
  readonly scopeIds: MemberScopeIds
  readonly userId: number
}

/** 応答待ちの書き込み。`userId` が null なら全行。 */
interface Holder {
  readonly prefixes: readonly string[]
  readonly userId: number | null
}
const holders = shallowReactive(new Set<Holder>())

/** 始められない理由。i18n の `teamAffiliations.member_write_busy.*`。 */
export type MemberWriteBusy = 'same_member' | 'member_writing' | 'group_writing'
type Extent = 'row' | 'scope'
/**
 * 同じスコープの組み合わせ表（[これから始める書き込み][応答待ちの書き込み] → 拒否の理由。null は両立する）。
 * 行と行は同じ利用者だけが競合する。全行と全行は、グループごとの対象キーと BE の行ロックが直列にし、別のグループの
 * 保存は両立する。
 */
const CONFLICTS: Readonly<Record<Extent, Readonly<Record<Extent, MemberWriteBusy | null>>>> = {
  row: { row: 'same_member', scope: 'group_writing' },
  scope: { row: 'member_writing', scope: null },
}
const extentOf = (userId: number | null): Extent => userId === null ? 'scope' : 'row'
/**
 * 印（スコープごと → 利用者 → 書き込みの番号）。表示中の一覧のうち、まだその書き込みより後の取得を反映していない
 * ものがある間だけ持つ（`sweep`）。後から開く一覧は、開いた時点の番号を反映済みとして始め、取得も書き込みより後に
 * なるので、印が無くても取り直し漏れは起きない。書き込みの途中で開いた一覧には、完了の時点で登録があるので残る。
 */
const writtenAt = shallowReactive(new Map<string, Map<number | typeof EVERY_ROW, number>>())
const EVERY_ROW = 'every-row'
/** 表示中の一覧。 */
const lists = new Set<{ scope: () => { scopeType: MemberRow['scopeType'], scopeIds: MemberScopeIds }, synced: () => number }>()
let tick = 0

function scopePrefixes(scopeType: MemberRow['scopeType'], scopeIds: MemberScopeIds): string[] {
  return scopeIds.filter(id => id !== null && id !== undefined && id !== '').map(id => `${scopeType}:${id}:`)
}
function busyFor(prefixes: readonly string[], userId: number | null): MemberWriteBusy | null {
  for (const holder of holders) {
    if (!holder.prefixes.some(prefix => prefixes.includes(prefix))) continue
    const reason = CONFLICTS[extentOf(userId)][extentOf(holder.userId)]
    if (reason !== null && (reason !== 'same_member' || holder.userId === userId)) return reason
  }
  return null
}
/** その行（`userId` が null ならスコープの全行）への書き込みを、いま始められない理由。始められれば null。 */
export const memberWriteBusy = (
  target: { scopeType: MemberRow['scopeType'], scopeIds: MemberScopeIds, userId: number | null },
): MemberWriteBusy | null => busyFor(scopePrefixes(target.scopeType, target.scopeIds), target.userId)
export const isMemberRowWriting = (row: MemberRow): boolean => memberWriteBusy(row) !== null
/** いまの番号。取得を始める前に控え、反映した取得がどの書き込みより後かを比べる。 */
export const memberRowTick = (): number => tick
/**
 * スコープの中で、`since` より後に書き換えられた行の利用者と、その書き込みの番号の最大（無ければ 0）。`all` は全行に
 * 及ぶ書き込みがあった。
 */
export function memberRowsWrittenSince(
  scopeType: MemberRow['scopeType'],
  scopeIds: MemberScopeIds,
  since: number,
): { userIds: Set<number>, all: boolean, latest: number } {
  const userIds = new Set<number>()
  let all = false
  let latest = 0
  for (const prefix of scopePrefixes(scopeType, scopeIds)) {
    for (const [userId, at] of writtenAt.get(prefix) ?? []) {
      if (at <= since) continue
      if (userId === EVERY_ROW) all = true
      else userIds.add(userId)
      latest = Math.max(latest, at)
    }
  }
  return { userIds, all, latest }
}

/** 表示中のどの一覧も待っていない印を回収する。 */
function sweep(): void {
  const shown = [...lists].map(list => {
    const { scopeType, scopeIds } = list.scope()
    return { prefixes: scopePrefixes(scopeType, scopeIds), synced: list.synced() }
  })
  for (const [prefix, rows] of writtenAt) {
    for (const [userId, at] of rows) {
      if (!shown.some(list => list.synced < at && list.prefixes.includes(prefix))) rows.delete(userId)
    }
    if (rows.size === 0) writtenAt.delete(prefix)
  }
}

/**
 * 表示中の一覧を登録する（破棄で解除）。`synced` は表示中の行を取った取得の番号を返し、それが進んだら返り値の
 * `synced()` を呼ぶ。
 */
export function registerMemberList(
  scope: () => { scopeType: MemberRow['scopeType'], scopeIds: MemberScopeIds },
  synced: () => number,
): { synced: () => void } {
  // SSR では破棄が走らないので、モジュールで持つ状態へ登録しない。
  if (!isClientRuntime()) return { synced: () => {} }
  const list = { scope, synced }
  lists.add(list)
  onScopeDispose(() => {
    lists.delete(list)
    sweep()
  })
  return { synced: sweep }
}

/** テストで、モジュール共有の状態に溜まっている件数を確かめる。 */
export function memberRowRegistrySizes() {
  return { writing: holders.size, lists: lists.size, marks: memberRowMarkCount() }
}

/** テストで、持っている印の件数を確かめる。 */
export function memberRowMarkCount(): number {
  return [...writtenAt.values()].reduce((count, rows) => count + rows.size, 0)
}

/** 排他の唯一の取得口。始められなければ null。返す関数で終える。`changed` は行が変わったか（結果が分からない場合を含む）。 */
function acquire(
  scopeType: MemberRow['scopeType'],
  scopeIds: MemberScopeIds,
  userId: number | null,
): ((changed: boolean) => void) | null {
  // サーバーでは利用者の操作が無いので、何も持たない。
  if (!isClientRuntime()) return () => {}
  const prefixes = scopePrefixes(scopeType, scopeIds)
  if (busyFor(prefixes, userId) !== null) return null
  const holder: Holder = { prefixes, userId }
  holders.add(holder)
  let done = false
  return (changed) => {
    if (done) return
    done = true
    // 印を先に付ける（書き込み中でなくなった行が、古くないように見える瞬間を作らない）。
    if (changed) mark(scopeType, scopeIds, userId ?? EVERY_ROW)
    holders.delete(holder)
  }
}
/** 行の書き込みを始める。 */
export const beginMemberRowWrite = (row: MemberRow) => acquire(row.scopeType, row.scopeIds, row.userId)
/** スコープの全行に及ぶ書き込みを始める。 */
export const beginMemberScopeWrite = (scopeType: MemberRow['scopeType'], scopeIds: MemberScopeIds) =>
  acquire(scopeType, scopeIds, null)

function mark(scopeType: MemberRow['scopeType'], scopeIds: MemberScopeIds, target: number | typeof EVERY_ROW): void {
  tick++
  for (const prefix of scopePrefixes(scopeType, scopeIds)) {
    const rows = writtenAt.get(prefix) ?? shallowReactive(new Map<number | typeof EVERY_ROW, number>())
    rows.set(target, tick)
    writtenAt.set(prefix, rows)
  }
  sweep()
}

export function resetMemberRowWrites(): void {
  holders.clear()
  writtenAt.clear()
  lists.clear()
  tick = 0
}
