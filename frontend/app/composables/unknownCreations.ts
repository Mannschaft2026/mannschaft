/**
 * 送り直すと重複ができる書き込み（作成・複製）のうち、反映されたか分からないものの記録（陣 A4-7 T8a。CMP-261217-2355）。
 *
 * 排他のロック（対象ごと。`useViewWriteOperations`）とは別に、作った内容ごとに持つ。別の作成の成功・拒否・結果不明で
 * 消えない。消えるのは次の場合だけ。
 * - その内容が、送った後に取得した一覧で確認できた（送る前から一覧にあったグループは数えない）。確認に使えるのは、
 *   権限の集合が完全に一致すると確かめられた行だけ。範囲外の名前が隠れた行（`restrictedByExtendedScope`）は候補に
 *   しない（別の管理者が開放中に作った、範囲外も持つ同名のグループと取り違える）。隠れた行で別物とも判定しない。一覧の 1 グループ
 *   （ID）で解消できる記録は 1 件だけで、古い記録から対応付ける。応答で作成できたと分かったグループは対応付けない。
 * - 利用者がその記録を消した。
 * - 利用者のセッションが終わった（ログアウト・強制ログアウト・別の利用者への切替。`useAuthStore`）。記録は
 *   その利用者のもので、前の利用者の応答が後から届いても作り直さない。
 * 同じ利用者のセッションの中では、スコープや画面を離れても消さない（戻ったときも確認を求める）。別のスコープの画面には出さない。
 * ページを読み込み直すと消える（FE だけの対応の限界）。
 */
import { reactive, shallowReactive, watch } from 'vue'
import { fullPermissionNames } from '~/utils/permissionGroupFingerprint'

export interface CreatedContent {
  readonly name: string
  readonly targetRole: string
  readonly permissions: readonly string[]
  /** 複製元。 */
  readonly sourceId?: number
}

export interface UnknownCreation extends CreatedContent {
  /**
   * 送信を始める時点までに一度でも見えたグループ（`knownGroupIds`）。一覧を一度も見ていなければ null
   * （一覧では確認できたことにしない）。
   */
  readonly knownIds: ReadonlySet<number> | null
  readonly id: number
  readonly kind: 'groupCreate' | 'groupDuplicate'
  /** `team:7` の形。 */
  readonly scope: string
  /** この作成が内容を変える一覧のスコープ（`groupListScopes`）。 */
  readonly lists: readonly string[]
  /** 送った時点の通し番号。これより後に始まった取得で確認できる。 */
  readonly tick: number
  /** 一覧で確認できた（記録は役目を終えた）。 */
  confirmed: boolean
}

interface ListedGroup {
  id: number
  name: string
  targetRole?: string
  permissions?: readonly string[]
  /** 閉鎖中に範囲外を含む（名前が隠れていることがある）。 */
  restrictedByExtendedScope?: boolean
  retainedByExtendedScope?: readonly string[]
}

const records = shallowReactive<UnknownCreation[]>([])
let sequence = 0
/** 記録をまとめて消した回数（利用者のセッションの区切り）。 */
let session = 0

/** 送信を始めた利用者のセッション。結果が分からなかったときの記録に添える。 */
export const unknownCreationSession = (): number => session

/** `startedSession` の後に利用者のセッションが終わっていれば、記録しない（null）。 */
export function recordUnknownCreation(
  creation: Omit<UnknownCreation, 'id' | 'confirmed'>,
  startedSession: number,
): UnknownCreation | null {
  if (startedSession !== session) return null
  const record = reactive({ ...creation, id: ++sequence, confirmed: false }) as UnknownCreation
  records.push(record)
  return record
}

export const unknownCreationsOf = (scope: string | null, kind: UnknownCreation['kind']): UnknownCreation[] =>
  records.filter(record => record.scope === scope && record.kind === kind)

function removeWhere(matches: (record: UnknownCreation) => boolean): void {
  for (let i = records.length - 1; i >= 0; i--) {
    if (matches(records[i]!)) records.splice(i, 1)
  }
}
export const dismissUnknownCreation = (id: number): void => removeWhere(record => record.id === id)
/** 記録の解消に使った、または確定した作成でできたグループの ID。二度は対応付けない。 */
const claimedGroupIds = new Set<number>()
export const claimCreatedGroup = (groupId: number): void => {
  claimedGroupIds.add(groupId)
}
/**
 * これまでに取得したどれかの一覧にあったグループ。画面に出した一覧だけでなく、送る直前の照合など採用しない取得も
 * 含める（`useTeamMembers` などの一覧の取得がここを通す）。ID だけなので、利用者が変わっても持ち続ける。
 */
const seenGroupIds = new Set<number>()
let listSeen = false
export function observeGroups(groups: readonly { id: number }[]): void {
  listSeen = true
  for (const group of groups) seenGroupIds.add(group.id)
}
/** グループ一覧の取得は、すべて応答をこれに渡す（`fetchWithView` の `onData`）。 */
export function observeGroupList(body: { data?: readonly { id: number }[] } | null | undefined): void {
  if (body?.data) observeGroups(body.data)
}
/** 送る前から存在したと分かるグループ。記録の `knownIds` はこれだけで作る。 */
export const knownGroupIds = (): ReadonlySet<number> | null => listSeen ? new Set(seenGroupIds) : null

/** テストで、前の試行の記録と見えたグループを持ち越さないためのもの。 */
export function resetUnknownCreations(): void {
  clearUnknownCreations()
  seenGroupIds.clear()
  listSeen = false
}
export function clearUnknownCreations(): void {
  session++
  claimedGroupIds.clear()
  removeWhere(() => true)
}

function isCreated(record: UnknownCreation, group: ListedGroup): boolean {
  if (!record.knownIds || record.knownIds.has(group.id)) return false
  // 権限の集合が完全に分からない行（範囲外の名前が隠れている）は、一致とも別物とも言えないので候補にしない。
  const names = fullPermissionNames(group)
  if (names === null) return false
  const permissions = new Set(names)
  return group.name === record.name && group.targetRole === record.targetRole
    && permissions.size === record.permissions.length && record.permissions.every(name => permissions.has(name))
}

/** 画面が採用した一覧（`started` に取得を始めた）で、作られたと確認できた記録を解消する。 */
export function confirmUnknownCreations(scopes: readonly string[], started: number, groups: readonly ListedGroup[]): void {
  observeGroups(groups)
  const listed = [...groups].sort((a, b) => a.id - b.id)
  // 記録は古い順に並んでいる。先に対応付けを決めてから解消する。
  const confirmed = new Set<UnknownCreation>()
  for (const record of records) {
    if (started <= record.tick || !record.lists.some(scope => scopes.includes(scope))) continue
    const group = listed.find(item => !claimedGroupIds.has(item.id) && isCreated(record, item))
    if (!group) continue
    claimedGroupIds.add(group.id)
    confirmed.add(record)
  }
  removeWhere((record) => {
    if (!confirmed.has(record)) return false
    record.confirmed = true
    return true
  })
}

/**
 * 表示中の記録のうち、一覧で確認できて解消されたものを受け取る。解消した直後に同期して呼ぶので、受け手は
 * その時点の入力を見比べられる。
 */
export function onUnknownCreationConfirmed(records: () => UnknownCreation[], handle: (record: UnknownCreation) => void): void {
  watch(records, (_, before) => {
    for (const record of before) {
      if (record.confirmed) handle(record)
    }
  }, { flush: 'sync' })
}
