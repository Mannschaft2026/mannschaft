package com.mannschaft.app.membership.domain;

/**
 * 在籍行を作る理由の区分。入会の窓口へ明示的に伝え、自由文字列の入会経路（source）からは推測しない。
 *
 * <p>外部へ「参加」を知らせるのは {@link #NEW} だけ（送信 Webhook。F09.9）。</p>
 */
public enum MembershipJoinCause {

    /** 新しい参加（招待の承諾・参加申請の承認・作成者本人など）。 */
    NEW,

    /** 役割変更に伴う在籍区分の付け替え。利用者はもともとスコープにいるので、参加ではない。 */
    ROLE_KIND_CHANGE,

    /** 本来あるはずの在籍行の補填（オーナー譲渡など）。参加ではない。 */
    BACKFILL
}
