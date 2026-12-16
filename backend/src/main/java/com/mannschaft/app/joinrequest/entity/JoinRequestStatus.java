package com.mannschaft.app.joinrequest.entity;

/**
 * 参加申請のステータス（柱③-A・CMP-260901-1538）。
 *
 * <p>{@code PENDING} だけが非終端状態で、{@code APPROVED}/{@code REJECTED}（管理者の審査）と
 * {@code WITHDRAWN}（申請者本人の取消・CMP-260909-1033）はいずれも終端状態。終端状態の行は履歴として
 * 同じ申請者・同じスコープに何件でも並び得る（一意性は PENDING 行だけに掛かる。
 * {@link JoinRequestEntity#getPendingUq()} を参照）。</p>
 */
public enum JoinRequestStatus {
    PENDING,
    APPROVED,
    REJECTED,
    /** 申請者本人が PENDING 中に取り消した（CMP-260909-1033）。 */
    WITHDRAWN
}
