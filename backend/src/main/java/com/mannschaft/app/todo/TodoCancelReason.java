package com.mannschaft.app.todo;

/**
 * ToDo が<b>システムによって</b>取り消された由来（{@code todos.cancel_reason}・CMP-261203-1211）。
 *
 * <p>理由が入るのは {@code TodoEntity#cancelBySystem} で CANCELLED にしたときだけ。本人の操作による取消・
 * 由来の分からない取消（列の追加前の取消済みデータを含む）・未取消は {@code NULL}。CANCELLED 以外へ移ると
 * {@code NULL} に戻る。シフト表のアーカイブ解除（CMP-261203-1211 PR-2）が、アーカイブで取り消した ToDo だけを
 * 戻すための判定に使う。</p>
 *
 * <p>DB は {@code VARCHAR(32) NULL}（CHECK 制約なし。不変条件は Entity で守る）。</p>
 */
public enum TodoCancelReason {

    /** シフト表のアーカイブ（ARCHIVED 遷移）に伴い、シフト ToDo を取り消した。 */
    SHIFT_ARCHIVED,

    /** シフト枠の割当を外されたため、その人の個人シフト ToDo を取り消した（実行時の後始末・整合バッチ）。 */
    SHIFT_UNASSIGNED
}
