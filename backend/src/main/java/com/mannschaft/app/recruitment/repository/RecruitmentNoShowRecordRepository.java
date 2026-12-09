package com.mannschaft.app.recruitment.repository;

import com.mannschaft.app.recruitment.entity.RecruitmentNoShowRecordEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * F03.11 Phase 5b: 無断キャンセル記録リポジトリ。
 */
public interface RecruitmentNoShowRecordRepository extends JpaRepository<RecruitmentNoShowRecordEntity, Long> {

    /** 同時の二重申立で通知を重複させないため、申立判定中は記録行をロックする。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM RecruitmentNoShowRecordEntity r WHERE r.id = :recordId")
    Optional<RecruitmentNoShowRecordEntity> findByIdForDisputeUpdate(@Param("recordId") Long recordId);

    /**
     * 記録の本人か（素の読み取り・行ロックなし）。エンティティを読み込まないので、後続の
     * {@link #findByIdForDisputeUpdate} が同じ永続化コンテキストの古い状態を掴まない。
     */
    boolean existsByIdAndUserId(Long id, Long userId);

    /** NO_SHOW 期限の設定値を、論理削除済み募集も含めて一括取得する。 */
    @Query(value = """
            SELECT r.id AS recordId, COALESCE(s.dispute_allowed_days, 30) AS allowedDays
            FROM recruitment_no_show_records r
            JOIN recruitment_listings l ON l.id = r.listing_id
            LEFT JOIN recruitment_penalty_settings s
              ON s.scope_type = l.scope_type AND s.scope_id = l.scope_id
            WHERE r.id IN (:recordIds)
            """, nativeQuery = true)
    List<NoShowDisputeDays> findDisputeDaysByRecordIds(@Param("recordIds") List<Long> recordIds);

    interface NoShowDisputeDays {
        Long getRecordId();
        Integer getAllowedDays();
    }

    List<RecruitmentNoShowRecordEntity> findByUserId(Long userId);

    Optional<RecruitmentNoShowRecordEntity> findByParticipantId(Long participantId);

    /** 確定済みNO_SHOWのうち指定期間内のユーザー件数（ペナルティ閾値判定用）。 */
    @Query("""
            SELECT COUNT(r) FROM RecruitmentNoShowRecordEntity r
            WHERE r.userId = :userId
              AND r.confirmed = true
              AND (r.disputeResolution <> 'REVOKED' OR r.disputeResolution IS NULL)
              AND r.recordedAt >= :since
            """)
    long countConfirmedNoShows(@Param("userId") Long userId, @Param("since") LocalDateTime since);

    String CONFIRMED_NOT_EXCLUDED = """
            r.confirmed = TRUE
              AND (r.dispute_resolution IS NULL OR r.dispute_resolution <> 'REVOKED')
              AND NOT EXISTS (
                  SELECT 1 FROM recruitment_no_show_waiver_records w WHERE w.no_show_record_id = r.id)
            """;

    // 既存の DATETIME 列は UTC で保存する。基準時刻は数値で渡し、JDBC や JVM のタイムゾーンに依存させない。
    String PENALTY_COUNT_FROM = """
            FROM recruitment_no_show_records r
            JOIN recruitment_listings l ON l.id = r.listing_id
            WHERE r.user_id = :userId AND
            """ + CONFIRMED_NOT_EXCLUDED + """
              AND r.recorded_at >= DATE_SUB(TIMESTAMPADD(MICROSECOND, :cutoffMicros, '1970-01-01 00:00:00'), INTERVAL :periodDays DAY)
              AND r.recorded_at <= TIMESTAMPADD(MICROSECOND, :cutoffMicros, '1970-01-01 00:00:00')
              AND (:allScopes = TRUE OR (l.scope_type = :scopeType AND l.scope_id = :scopeId))
            """;

    String OWN_SCOPE_FROM = """
            FROM recruitment_no_show_records r
            JOIN recruitment_listings l ON l.id = r.listing_id
            WHERE l.scope_type = :scopeType AND l.scope_id = :scopeId
            """;

    // 有効で現在適用中の制限の集計に含まれる欠席記録だけを候補にする。
    // ネイティブ SQL の結合で、募集が論理削除されていても集計対象のスコープを特定する。
    String CONTRIBUTES_TO_ACTIVE_PENALTY = """
              AND EXISTS (
                  SELECT 1 FROM recruitment_user_penalties p
                  JOIN recruitment_penalty_settings s ON s.id = p.triggered_by_setting_id
                  WHERE p.user_id = r.user_id AND p.penalty_type = 'NO_SHOW'
                    AND p.lifted_at IS NULL AND p.expires_at > TIMESTAMPADD(MICROSECOND, :cutoffMicros, '1970-01-01 00:00:00') AND s.is_enabled = TRUE
                    AND r.recorded_at >= DATE_SUB(TIMESTAMPADD(MICROSECOND, :cutoffMicros, '1970-01-01 00:00:00'), INTERVAL s.threshold_period_days DAY)
                    AND (p.scope_type = 'GLOBAL' OR
                         (p.scope_type = l.scope_type AND p.scope_id = l.scope_id
                          AND s.scope_type = l.scope_type AND s.scope_id = l.scope_id)))
            """;

    String WAIVER_CANDIDATES_FROM = OWN_SCOPE_FROM + " AND " + CONFIRMED_NOT_EXCLUDED + """
              AND r.recorded_at <= TIMESTAMPADD(MICROSECOND, :cutoffMicros, '1970-01-01 00:00:00')
            """ + CONTRIBUTES_TO_ACTIVE_PENALTY;

    String WAIVER_RECORD_COLUMNS = """
            SELECT r.id AS recordId, r.user_id AS userId,
                TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', r.recorded_at) AS recordedAtMicros
            """;

    /** 処分の発動と日次再計算では、免除と同じ条件で集計対象の欠席記録を絞る。 */
    @Query(value = "SELECT COUNT(*) " + PENALTY_COUNT_FROM, nativeQuery = true)
    long countConfirmedNoShowsForPenalty(
            @Param("userId") Long userId,
            @Param("periodDays") int periodDays,
            @Param("allScopes") boolean allScopes,
            @Param("scopeType") String scopeType,
            @Param("scopeId") Long scopeId,
            @Param("cutoffMicros") long cutoffMicros);

    /** 同じ行集合と基準時刻を使い、免除前後を1つの SQL 文で比較する。 */
    @Query(value = """
            SELECT COUNT(*) AS beforeCount,
                COUNT(CASE WHEN r.id IN (:selectedIds) THEN 1 END) AS selectedCount
            """ + PENALTY_COUNT_FROM, nativeQuery = true)
    WaiverCounts countForWaiver(
            @Param("userId") Long userId, @Param("periodDays") int periodDays,
            @Param("allScopes") boolean allScopes, @Param("scopeType") String scopeType,
            @Param("scopeId") Long scopeId, @Param("cutoffMicros") long cutoffMicros,
            @Param("selectedIds") List<Long> selectedIds);

    @Query(value = WAIVER_RECORD_COLUMNS + WAIVER_CANDIDATES_FROM + " ORDER BY r.recorded_at DESC, r.id DESC",
            countQuery = "SELECT COUNT(*) " + WAIVER_CANDIDATES_FROM, nativeQuery = true)
    Page<WaiverRecord> findWaiverAnchors(
            @Param("scopeType") String scopeType, @Param("scopeId") Long scopeId,
            @Param("cutoffMicros") long cutoffMicros, Pageable page);

    @Query(value = WAIVER_RECORD_COLUMNS + WAIVER_CANDIDATES_FROM + " AND r.user_id = :userId ORDER BY r.id",
            nativeQuery = true)
    List<WaiverRecord> findWaiverCandidates(
            @Param("scopeType") String scopeType, @Param("scopeId") Long scopeId, @Param("userId") Long userId,
            @Param("cutoffMicros") long cutoffMicros);

    @Query(value = WAIVER_RECORD_COLUMNS + OWN_SCOPE_FROM + " AND r.id = :recordId", nativeQuery = true)
    Optional<WaiverRecord> findOwnWaiverAnchor(
            @Param("scopeType") String scopeType, @Param("scopeId") Long scopeId, @Param("recordId") Long recordId);

    @Query(value = "SELECT COUNT(*) " + OWN_SCOPE_FROM + " AND r.user_id = :userId AND r.id IN (:recordIds)",
            nativeQuery = true)
    long countOwnWaiverRecords(
            @Param("scopeType") String scopeType, @Param("scopeId") Long scopeId,
            @Param("userId") Long userId, @Param("recordIds") List<Long> recordIds);

    interface WaiverRecord {
        Long getRecordId();
        Long getUserId();
        long getRecordedAtMicros();
    }

    interface WaiverCounts {
        long getBeforeCount();
        long getSelectedCount();
    }

    /** 確定時に元募集のスコープを読む。論理削除・モデレーション非表示も含める。 */
    @Query(value = """
            SELECT l.scope_type AS scopeType, CAST(l.scope_id AS SIGNED) AS scopeId
            FROM recruitment_no_show_records r
            JOIN recruitment_listings l ON l.id = r.listing_id
            WHERE r.id = :recordId
            """, nativeQuery = true)
    Optional<PenaltySourceScope> findPenaltySourceScope(@Param("recordId") Long recordId);

    interface PenaltySourceScope {
        String getScopeType();
        Long getScopeId();
    }

    /** 仮マーク（confirmed=FALSE）かつ指定時間を経過したレコード（確定バッチ用）。 */
    @Query("""
            SELECT r FROM RecruitmentNoShowRecordEntity r
            WHERE r.confirmed = false
              AND r.recordedAt <= :before
            ORDER BY r.id
            """)
    List<RecruitmentNoShowRecordEntity> findUnconfirmedBefore(@Param("before") LocalDateTime before);

    /**
     * 指定募集枠に紐づく<b>未解決の異議申立</b>（{@code disputed = TRUE} かつ
     * {@code dispute_resolution IS NULL}）を取得する（#2497 募集枠論理削除時の自動取下げ用）。
     *
     * <p><b>意図的に {@code RecruitmentListingEntity} を JOIN しない。</b>
     * 兄弟の {@link #findByScopeTypeAndScopeId} / {@link #findByIdAndScopeTypeAndScopeId} は
     * スコープ境界を得るために募集枠を JOIN しており、募集枠側の
     * {@code @SQLRestriction("deleted_at IS NULL")} が効く。そのため<b>募集枠を論理削除した後は
     * 配下の NO_SHOW 記録を一切引けなくなる</b>（これが #2497 の根本原因＝異議が永久に未解決のまま
     * ペナルティに算入され続ける）。本クエリは論理削除の直後に呼ばれるため、募集枠に依存しない
     * {@code listing_id} 直引きにする必要がある。呼出元（{@code RecruitmentListingService#archive}）が
     * 募集枠エンティティの取得時に既にスコープ権限を検証済みであり、帰属は {@code listingId} が担保する。</p>
     *
     * @param listingId 募集枠 ID
     * @return 未解決の異議申立を持つ NO_SHOW 記録（0 件なら空リスト）
     */
    List<RecruitmentNoShowRecordEntity> findByListingIdAndDisputedTrueAndDisputeResolutionIsNull(Long listingId);

    /** スコープ内の NO_SHOW 記録一覧（管理者用）。 */
    @Query("""
            SELECT r FROM RecruitmentNoShowRecordEntity r
            JOIN RecruitmentListingEntity l ON l.id = r.listingId
            WHERE l.scopeType = :scopeType
              AND l.scopeId = :scopeId
            ORDER BY r.recordedAt DESC
            """)
    List<RecruitmentNoShowRecordEntity> findByScopeTypeAndScopeId(
            @Param("scopeType") com.mannschaft.app.recruitment.RecruitmentScopeType scopeType,
            @Param("scopeId") Long scopeId);

    /** PERSONAL の所有者本人が作成した募集枠の記録だけを返す。 */
    @Query("""
            SELECT r FROM RecruitmentNoShowRecordEntity r
            JOIN RecruitmentListingEntity l ON l.id = r.listingId
            WHERE l.scopeType = :scopeType AND l.scopeId = :scopeId AND l.createdBy = :createdBy
            ORDER BY r.recordedAt DESC
            """)
    List<RecruitmentNoShowRecordEntity> findByScopeTypeAndScopeIdAndCreatedBy(
            @Param("scopeType") com.mannschaft.app.recruitment.RecruitmentScopeType scopeType,
            @Param("scopeId") Long scopeId, @Param("createdBy") Long createdBy);

    /**
     * スコープ帰属を検証しながら NO_SHOW 記録を 1 件取得する（管理操作用）。
     *
     * <p>NO_SHOW 記録は自身にスコープ列を持たず、紐づく募集枠（{@code recruitment_listings}）の
     * {@code scope_type}/{@code scope_id} が唯一のテナント境界である。よって管理者向けの
     * 単票操作では、パス由来の親スコープに対する権限確認（{@code checkAdminOrAbove}）だけでなく
     * 「その記録が本当に当該スコープに属するか」をこのクエリで併せて検証する必要がある。
     * {@code findById} での直引きは、自スコープの管理者が他スコープの記録 ID を URL に差し込む
     * テナント越境（BOLA）を許してしまう。</p>
     *
     * <p>兄弟の {@link #findByScopeTypeAndScopeId} と同じ JOIN 条件を単票向けに絞ったもの。
     * 不在・越境のいずれも {@link java.util.Optional#empty()} に畳み込まれるため、
     * 呼出元が同一の {@code NO_SHOW_RECORD_NOT_FOUND} を投げることで ID の実在も秘匿できる。</p>
     */
    @Query("""
            SELECT r FROM RecruitmentNoShowRecordEntity r
            JOIN RecruitmentListingEntity l ON l.id = r.listingId
            WHERE r.id = :recordId
              AND l.scopeType = :scopeType
              AND l.scopeId = :scopeId
            """)
    Optional<RecruitmentNoShowRecordEntity> findByIdAndScopeTypeAndScopeId(
            @Param("recordId") Long recordId,
            @Param("scopeType") com.mannschaft.app.recruitment.RecruitmentScopeType scopeType,
            @Param("scopeId") Long scopeId);

    /** PERSONAL 裁定時の作成者検証を JOIN 条件に含める。 */
    @Query("""
            SELECT r FROM RecruitmentNoShowRecordEntity r
            JOIN RecruitmentListingEntity l ON l.id = r.listingId
            WHERE r.id = :recordId AND l.scopeType = :scopeType
              AND l.scopeId = :scopeId AND l.createdBy = :createdBy
            """)
    Optional<RecruitmentNoShowRecordEntity> findByIdAndScopeTypeAndScopeIdAndCreatedBy(
            @Param("recordId") Long recordId,
            @Param("scopeType") com.mannschaft.app.recruitment.RecruitmentScopeType scopeType,
            @Param("scopeId") Long scopeId, @Param("createdBy") Long createdBy);
}
