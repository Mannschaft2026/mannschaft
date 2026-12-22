package com.mannschaft.app.chart.repository;

import com.mannschaft.app.chart.entity.ChartRecordEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * カルテレコードリポジトリ。
 */
public interface ChartRecordRepository extends JpaRepository<ChartRecordEntity, Long> {

    /**
     * チーム内のカルテ一覧をページング取得する（ピン留め優先→来店日降順）。
     */
    Page<ChartRecordEntity> findByTeamIdOrderByIsPinnedDescVisitDateDesc(Long teamId, Pageable pageable);

    /**
     * チーム内の特定顧客のカルテ一覧をページング取得する。
     */
    Page<ChartRecordEntity> findByTeamIdAndCustomerUserIdOrderByIsPinnedDescVisitDateDesc(
            Long teamId, Long customerUserId, Pageable pageable);

    /**
     * IDとチームIDでカルテを取得する。
     */
    Optional<ChartRecordEntity> findByIdAndTeamId(Long id, Long teamId);

    /**
     * 顧客本人に共有済みのカルテを1件引く（マイカルテ詳細。CMP-261205-2113 AC-15）。
     * 他人のカルテ・共有されていないカルテ・論理削除済みカルテは空。
     */
    Optional<ChartRecordEntity> findByIdAndCustomerUserIdAndIsSharedToCustomerTrue(Long id, Long customerUserId);

    /**
     * 顧客に共有されたカルテ一覧を取得する。
     */
    Page<ChartRecordEntity> findByCustomerUserIdAndIsSharedToCustomerTrueOrderByVisitDateDesc(
            Long customerUserId, Pageable pageable);

    /**
     * 顧客に共有されたカルテを特定チームでフィルタして取得する。
     */
    Page<ChartRecordEntity> findByCustomerUserIdAndTeamIdAndIsSharedToCustomerTrueOrderByVisitDateDesc(
            Long customerUserId, Long teamId, Pageable pageable);

    /**
     * キーワード検索。
     */
    @Query(value = "SELECT * FROM chart_records WHERE deleted_at IS NULL AND team_id = :teamId " +
            "AND (chief_complaint LIKE CONCAT('%', :keyword, '%') " +
            "OR treatment_note LIKE CONCAT('%', :keyword, '%') " +
            "OR next_recommendation LIKE CONCAT('%', :keyword, '%')) " +
            "ORDER BY is_pinned DESC, visit_date DESC",
            countQuery = "SELECT COUNT(*) FROM chart_records WHERE deleted_at IS NULL AND team_id = :teamId " +
                    "AND (chief_complaint LIKE CONCAT('%', :keyword, '%') " +
                    "OR treatment_note LIKE CONCAT('%', :keyword, '%') " +
                    "OR next_recommendation LIKE CONCAT('%', :keyword, '%'))",
            nativeQuery = true)
    Page<ChartRecordEntity> searchByKeyword(@Param("teamId") Long teamId, @Param("keyword") String keyword, Pageable pageable);

    /**
     * 複合条件でカルテを検索する。
     */
    @Query("SELECT c FROM ChartRecordEntity c WHERE c.teamId = :teamId " +
            "AND (:customerUserId IS NULL OR c.customerUserId = :customerUserId) " +
            "AND (:staffUserId IS NULL OR c.staffUserId = :staffUserId) " +
            "AND (:visitDateFrom IS NULL OR c.visitDate >= :visitDateFrom) " +
            "AND (:visitDateTo IS NULL OR c.visitDate <= :visitDateTo) " +
            "AND (:isSharedToCustomer IS NULL OR c.isSharedToCustomer = :isSharedToCustomer) " +
            "ORDER BY c.isPinned DESC, c.visitDate DESC")
    Page<ChartRecordEntity> findByFilters(
            @Param("teamId") Long teamId,
            @Param("customerUserId") Long customerUserId,
            @Param("staffUserId") Long staffUserId,
            @Param("visitDateFrom") LocalDate visitDateFrom,
            @Param("visitDateTo") LocalDate visitDateTo,
            @Param("isSharedToCustomer") Boolean isSharedToCustomer,
            Pageable pageable);

    /**
     * 特定顧客のピン留めカルテ数を取得する。
     */
    long countByTeamIdAndCustomerUserIdAndIsPinnedTrue(Long teamId, Long customerUserId);

    /**
     * 物理削除バッチ用: customer_user_id をNULLに更新する（退会ユーザーの匿名化）。
     */
    @Modifying
    @Query("UPDATE ChartRecordEntity c SET c.customerUserId = NULL WHERE c.customerUserId = :userId")
    int anonymizeCustomerUserId(@Param("userId") Long userId);

    /**
     * 孤児補正バッチ用: 退会済み（物理削除済み）ユーザーを参照している
     * {@code customer_user_id} を一括で NULL 化する。
     *
     * <p>{@code ChartPurgeEventListener} が {@link com.mannschaft.app.gdpr.event.AccountPurgedEvent}
     * の処理に失敗した場合、{@code customer_user_id} に削除済みユーザーの ID が残存する。
     * 本メソッドはその孤児を夜次バッチ（{@link com.mannschaft.app.chart.batch.ChartPurgeBackfillBatchService}）
     * で補正するために使用する。</p>
     *
     * <p>LEFT JOIN で {@code users} テーブルに一致しない行（= 物理削除済みユーザー）を対象にする。
     * FK 制約 {@code fk_cr_customer} は V62.013 で撤廃済みのため、JOIN 結果が NULL でも
     * 制約エラーは発生しない。</p>
     *
     * @return NULL 化した件数
     */
    @Modifying
    @Query(value = """
            UPDATE chart_records cr
            LEFT JOIN users u ON cr.customer_user_id = u.id
            SET cr.customer_user_id = NULL
            WHERE cr.customer_user_id IS NOT NULL AND u.id IS NULL
            """, nativeQuery = true)
    int anonymizeOrphanCustomerUserId();

    /**
     * 特定顧客のカルテ総件数を取得する（GDPR削除プレビュー用）。
     */
    long countByCustomerUserId(Long customerUserId);

    /**
     * 経過グラフ用に特定顧客のカルテIDと来店日を取得する。
     */
    @Query("SELECT c FROM ChartRecordEntity c WHERE c.teamId = :teamId AND c.customerUserId = :customerUserId " +
            "AND (:visitDateFrom IS NULL OR c.visitDate >= :visitDateFrom) " +
            "AND (:visitDateTo IS NULL OR c.visitDate <= :visitDateTo) " +
            "ORDER BY c.visitDate ASC")
    List<ChartRecordEntity> findForProgress(
            @Param("teamId") Long teamId,
            @Param("customerUserId") Long customerUserId,
            @Param("visitDateFrom") LocalDate visitDateFrom,
            @Param("visitDateTo") LocalDate visitDateTo);
}
