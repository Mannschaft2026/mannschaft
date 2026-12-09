package com.mannschaft.app.shift;

/**
 * シフト希望を誰が入力したか（CMP-261204-2259 管理者による希望の直接入力）。
 *
 * <p>F14.1 の代理入力（{@code is_proxy_input}・保護者などが本人に代わって入力する仕組み）とは別の軸である。
 * 代理入力は「本人の希望を代わりに書いた」もの、管理者入力は「シフト管理者がメンバーの希望を直接入力・変更した」もの。
 * 自動割当は両者を区別せず本人の希望と同じく扱い、統計（サマリー）では {@link #ADMIN} を件数で区別する。</p>
 */
public enum ShiftRequestInputSource {

    /** 本人が入力した（代理入力を含む）。本人が更新し直すと管理者入力の印は外れてこの値に戻る。 */
    SELF,

    /** シフト管理者（ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN）がメンバーに代わって入力・変更した。 */
    ADMIN
}
