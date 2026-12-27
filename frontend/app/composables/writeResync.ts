/**
 * 権限グループ系の書き込みの種類ごとに、再同期が要る一覧（陣 A4-7 T8a。CMP-261217-2355）。
 *
 * 不変条件: 書き込みの完了・結果不明の通知は、BE がその書き込みで変えるデータを表示しているすべての一覧に届ける。
 * 対応はここ 1 か所で決め、`useViewWriteOperations` の `run` が適用する（画面ごとに通知を書かない）。
 * 根拠は BE の `PermissionGroupService`:
 * - 作成・複製: グループと、その権限の紐付けだけ。
 * - 更新: 名前・対象ロール・権限。メンバー一覧の行は割当のグループ名を表示する。
 * - 削除: グループの割当（`user_permission_groups`）も消す。どの利用者が持っていたかは FE では分からない
 *   （一覧はページ単位）ので、そのスコープのメンバー行すべてを古いとみなす。
 * - 割当の置き換え・追加・解除: その利用者の行だけ。
 * メンバーのロール変更・除名・予定の色（`MemberTable`）は行単位の書き込みで、行の印（`useMemberRowWrites`）を直接使う。
 */
import type { MemberRow, MemberScopeIds } from '~/composables/useMemberRowWrites'

export interface MemberScope {
  readonly scopeType: MemberRow['scopeType']
  readonly scopeIds: MemberScopeIds
}

/** 書き込みの種類と、その影響範囲を指す値。影響するメンバー行がある種類は、行・スコープの指定が必須。 */
export type PermissionWrite =
  | { readonly kind: 'groupCreate' | 'groupDuplicate' }
  | { readonly kind: 'groupUpdate' | 'groupDelete', readonly members: MemberScope }
  | { readonly kind: 'assignmentReplace' | 'assignmentAdd', readonly row: MemberRow }

interface Resync {
  /** 同じスコープの権限グループ一覧（`subscribeScopeWrites`）へ知らせる。 */
  readonly groupLists: boolean
  /** メンバー一覧で古くなる行。 */
  readonly memberRows: 'none' | 'row' | 'scope'
}

export const WRITE_RESYNC: Readonly<Record<PermissionWrite['kind'], Resync>> = {
  groupCreate: { groupLists: true, memberRows: 'none' },
  groupDuplicate: { groupLists: true, memberRows: 'none' },
  groupUpdate: { groupLists: true, memberRows: 'scope' },
  groupDelete: { groupLists: true, memberRows: 'scope' },
  // 置き換えはメンバー側のダイアログから（グループ一覧の表示は変わらない）。
  assignmentReplace: { groupLists: false, memberRows: 'row' },
  // 追加はグループ側の画面から。一覧の採用で、結果が分からなかった書き込みの印を解消するので知らせる。
  assignmentAdd: { groupLists: true, memberRows: 'row' },
}

/**
 * 結果が分からない書き込みを送り直すと何が起きるか。`duplicate` は同じものがもう 1 つできる（BE に防ぐ制約が無い）ので、
 * 確定した拒否と同じ文言・同じ再送導線にせず、利用者が明示的に選んだときだけ送る（作成はフォーム、複製は管理画面）。
 * - 更新・置き換え・削除は同じ結果になる。割当の追加は、割当済みなら BE が何もしない。
 */
export const RESEND_EFFECT: Readonly<Record<PermissionWrite['kind'], 'same' | 'duplicate'>> = {
  groupCreate: 'duplicate',
  groupDuplicate: 'duplicate',
  groupUpdate: 'same',
  groupDelete: 'same',
  assignmentReplace: 'same',
  assignmentAdd: 'same',
}
/** `duplicate` の書き込みの結果が分からないときの案内。 */
export const UNKNOWN_OUTCOME_KEYS = {
  groupCreate: 'teamAffiliations.unknown_outcome.create',
  groupDuplicate: 'teamAffiliations.unknown_outcome.duplicate',
} as const
