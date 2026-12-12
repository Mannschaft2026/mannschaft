package com.mannschaft.app.payment.repository;

import com.mannschaft.app.payment.entity.ContentPaymentGateEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/**
 * コンテンツゲートリポジトリ。
 */
public interface ContentPaymentGateRepository extends JpaRepository<ContentPaymentGateEntity, Long> {

    /**
     * コンテンツ種別と ID でゲート一覧を取得する。
     */
    List<ContentPaymentGateEntity> findByContentTypeAndContentId(String contentType, Long contentId);

    /**
     * 指定種別で 1 件以上ゲートが設定されているコンテンツ ID を重複なしで返す
     * （グローバル検索 ARTICLE のゲート付き記事除外。CMP-261116-0722 PR-5）。
     */
    @org.springframework.data.jpa.repository.Query(
            "SELECT DISTINCT g.contentId FROM ContentPaymentGateEntity g WHERE g.contentType = :contentType")
    List<Long> findDistinctContentIdsByContentType(
            @org.springframework.data.repository.query.Param("contentType") String contentType);

    /**
     * 指定チームの課金項目に紐づく、指定種別のゲートのうち「未課金者からコンテンツを隠しうる」ものが
     * 1 件以上あるかを返す（1 以上なら有り。公開一覧の早期判定用。CMP-261125-2120）。
     *
     * <p>隠しうるゲートとは、{@code is_title_hidden = TRUE} のゲートと、判定で不整合（HIDDEN）になる
     * 論理削除済み・寄付（DONATION）の課金項目を指すゲートである（{@link com.mannschaft.app.payment.service.PaymentGateService}
     * の一括判定と同じ基準）。論理削除済みの項目も数えるため、{@code @SQLRestriction} の掛かるエンティティではなく
     * ネイティブ SQL で引く。課金項目はチームか組織のどちらか一方にだけ属する（{@code chk_pi_scope}）。</p>
     */
    @org.springframework.data.jpa.repository.Query(value = """
            SELECT COUNT(*) FROM (
                SELECT 1 FROM content_payment_gates g
                JOIN payment_items i ON i.id = g.payment_item_id
                WHERE g.content_type = :contentType
                  AND i.team_id = :teamId
                  AND (g.is_title_hidden = TRUE OR i.deleted_at IS NOT NULL OR i.type = 'DONATION')
                LIMIT 1
            ) hiding
            """, nativeQuery = true)
    long countHidingGatesOfTeam(
            @org.springframework.data.repository.query.Param("contentType") String contentType,
            @org.springframework.data.repository.query.Param("teamId") Long teamId);

    /**
     * 組織版。基準は {@link #countHidingGatesOfTeam(String, Long)} と同じ。
     */
    @org.springframework.data.jpa.repository.Query(value = """
            SELECT COUNT(*) FROM (
                SELECT 1 FROM content_payment_gates g
                JOIN payment_items i ON i.id = g.payment_item_id
                WHERE g.content_type = :contentType
                  AND i.organization_id = :organizationId
                  AND (g.is_title_hidden = TRUE OR i.deleted_at IS NOT NULL OR i.type = 'DONATION')
                LIMIT 1
            ) hiding
            """, nativeQuery = true)
    long countHidingGatesOfOrganization(
            @org.springframework.data.repository.query.Param("contentType") String contentType,
            @org.springframework.data.repository.query.Param("organizationId") Long organizationId);

    /** 指定種別・ID集合のゲートを一覧取得する（課金軸のバッチ判定用）。 */
    List<ContentPaymentGateEntity> findByContentTypeAndContentIdIn(
            String contentType, List<Long> contentIds);

    /**
     * コンテンツ種別と ID で全件削除する（一括設定の置換用）。
     */
    void deleteByContentTypeAndContentId(String contentType, Long contentId);

    /**
     * 支払い項目 ID で全件削除する（支払い項目論理削除時のクリーンアップ用）。
     */
    void deleteByPaymentItemId(Long paymentItemId);

    /**
     * 支払い項目 ID でゲート一覧をページング取得する。
     */
    Page<ContentPaymentGateEntity> findByPaymentItemIdIn(List<Long> paymentItemIds, Pageable pageable);

    /**
     * コンテンツ種別でフィルタしてゲート一覧をページング取得する。
     */
    Page<ContentPaymentGateEntity> findByPaymentItemIdInAndContentType(
            List<Long> paymentItemIds, String contentType, Pageable pageable);
}
