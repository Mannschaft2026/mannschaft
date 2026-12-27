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
import type { CreatedContent } from '~/composables/unknownCreations'
import type { MemberRow, MemberScopeIds } from '~/composables/useMemberRowWrites'

export interface MemberScope {
  readonly scopeType: MemberRow['scopeType']
  readonly scopeIds: MemberScopeIds
}

/** 書き込みの種類と、その影響範囲を指す値。影響するメンバー行がある種類は、行・スコープの指定が必須。 */
export type PermissionWrite =
  | { readonly kind: 'groupCreate' | 'groupDuplicate', readonly content: CreatedContent }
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

/** グループを新しく作る書き込みか（応答の `data.id` が作ったグループ）。 */
export const WRITE_CREATES: Readonly<Record<PermissionWrite['kind'], boolean>> = {
  groupCreate: true,
  groupDuplicate: true,
  groupUpdate: false,
  groupDelete: false,
  assignmentReplace: false,
  assignmentAdd: false,
}

/** 作成・複製（送り直すと重複ができる書き込み。`unknownCreations`）の結果が分からないときの案内。 */
export const UNKNOWN_OUTCOME_KEYS = {
  groupCreate: 'teamAffiliations.unknown_outcome.create',
  groupDuplicate: 'teamAffiliations.unknown_outcome.duplicate',
} as const

/** BE が複製のグループ名に付ける語（`PermissionGroupService.duplicatePermissionGroup`）。 */
export const DUPLICATE_NAME_SUFFIX = ' (コピー)'
