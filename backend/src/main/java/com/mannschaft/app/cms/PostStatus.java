package com.mannschaft.app.cms;

/**
 * ブログ記事の公開ステータス。
 *
 * <p>{@link #UNPUBLISHED}（非公開）は「一度公開した記事を作者か管理者が公開面から下げた状態」であり、
 * 公開前の下書き（{@link #DRAFT}）とは別の状態である（CMP-261202-1047）。公開面には出ず、作者と記事の
 * 書込スコープの ADMIN/DEPUTY_ADMIN の一覧に出る。published_at は保持し、予約公開バッチの対象にならない
 * （バッチは DRAFT だけを走査する）。遷移の規則は {@code BlogRanchNativeMutationRules#changeStatus}。</p>
 */
public enum PostStatus {
    DRAFT,
    PENDING_REVIEW,
    PENDING_SELF_REVIEW,
    PUBLISHED,
    REJECTED,
    ARCHIVED,
    UNPUBLISHED
}
