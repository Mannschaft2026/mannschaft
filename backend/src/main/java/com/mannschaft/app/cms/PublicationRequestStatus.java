package com.mannschaft.app.cms;

/**
 * 掲載申請（{@code blog_post_publication_requests.status}）の状態（CMP-261207-0834。仕様 F06.1「掲載申請フロー」）。
 *
 * <p>遷移は仕様の状態遷移表が正本: 申請で {@link #PENDING}（承認不要 ON なら {@link #APPROVED}）、
 * 作者の取消・連動で {@link #PENDING} → {@link #CANCELLED}、スコープ管理者の承認・却下で
 * {@link #PENDING} → {@link #APPROVED}／{@link #REJECTED}、取り下げ・連動で {@link #APPROVED} → {@link #WITHDRAWN}。
 * 表に無い遷移は 409 {@code CMS_008}。</p>
 */
public enum PublicationRequestStatus {
    /** 審査待ち。記事×掲載先ごとに 1 件まで（生成列 {@code pending_unique_key} の一意キー）。 */
    PENDING,
    /** 承認済み（写しがある、または再申請の承認で写しから外れた旧版）。 */
    APPROVED,
    /** 却下。 */
    REJECTED,
    /** 申請者の取消、または掲載元の削除・作者の退会申請の連動で取り消した。 */
    CANCELLED,
    /** 承認後に掲載を取り下げた（手動・連動）。 */
    WITHDRAWN
}
