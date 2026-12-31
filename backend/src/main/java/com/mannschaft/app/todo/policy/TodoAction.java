package com.mannschaft.app.todo.policy;

/**
 * TODO への操作（{@code docs/security/todo_access_policy_design.md} §2.1 の表の行に対応する）。
 *
 * <p>入口は {@link com.mannschaft.app.todo.security.TodoAccessGuard} へこの名前だけを渡す。
 * 誰に許すかは {@link TodoAccessPolicy} が決めるので、入口で条件を選ばない。</p>
 */
public enum TodoAction {
    /** 見る（詳細・子の一覧・コメント・共有メモ・履歴の閲覧、個人メモ）。 */
    VIEW,
    /** 状態・進捗を変える、コメント・共有メモを書く。 */
    PROGRESS,
    /** 担当者を変える・引き継ぐ。 */
    ASSIGN,
    /** 内容を直す（題名・期限・優先度・スケジュール連携・進捗の計算方法）。 */
    EDIT,
    /** 消す。 */
    DELETE,
    /** 戻す。 */
    RESTORE,
    /** 作る（対象の TODO が無く、スコープに対して判定する）。 */
    CREATE
}
