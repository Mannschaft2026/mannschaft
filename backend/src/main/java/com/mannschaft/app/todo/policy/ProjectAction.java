package com.mannschaft.app.todo.policy;

/**
 * プロジェクトとマイルストーンへの操作（{@code docs/security/project_access_policy_design.md} §2 の表の行に対応する）。
 *
 * <p>入口は {@link com.mannschaft.app.todo.security.ProjectAccessGuard} へこの名前だけを渡す。
 * 誰に許すかは {@link ProjectAccessPolicy} が決めるので、入口で条件を選ばない。</p>
 */
public enum ProjectAction {
    /** 見る（一覧・詳細・マイルストーン・ゲートの状態）。 */
    VIEW,
    /** 作る（対象のプロジェクトが無く、スコープに対して判定する）。 */
    CREATE,
    /** 直す・完了・再開・削除。 */
    EDIT,
    /** マイルストーンの作成・変更・削除。 */
    EDIT_MILESTONE,
    /** マイルストーンの完了。 */
    COMPLETE_MILESTONE,
    /** ゲートの設定（完了モード・初期化・TODO の並び替え）。 */
    CONFIGURE_GATE,
    /** ゲートの強制解除。 */
    FORCE_UNLOCK
}
