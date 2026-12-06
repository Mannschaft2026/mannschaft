package com.mannschaft.app.recruitment.repository;

import com.mannschaft.app.recruitment.PenaltyLiftReason;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.entity.RecruitmentUserPenaltyEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * F03.11 Phase 5b: ユーザーペナルティリポジトリ。
 */
public interface RecruitmentUserPenaltyRepository extends JpaRepository<RecruitmentUserPenaltyEntity, Long> {

    /** 異なる発動元の ALL_SCOPES 判定もユーザー単位で直列化する。 */
    @Query(value = "SELECT id FROM users WHERE id = :userId FOR UPDATE", nativeQuery = true)
    Long lockUserForPenalty(@Param("userId") Long userId);

    /** 管理中の Entity やトランザクションのスナップショットを使わず、未解除の対象行をロックする。 */
    @Query(value = """
            SELECT id FROM recruitment_user_penalties
            WHERE id = :id AND lifted_at IS NULL
            FOR UPDATE
            """, nativeQuery = true)
    Optional<Long> lockUnliftedPenalty(@Param("id") Long id);

    /** バッチが候補を読んだ後で別の処理が解除していた場合は 0 件のままにする。 */
    @Modifying
    @Query("""
            UPDATE RecruitmentUserPenaltyEntity p
            SET p.liftedAt = :liftedAt, p.liftedBy = null, p.liftReason = :reason
            WHERE p.id = :id AND p.liftedAt IS NULL
            """)
    int liftUnliftedPenalty(
            @Param("id") Long id,
            @Param("liftedAt") LocalDateTime liftedAt,
            @Param("reason") PenaltyLiftReason reason);

    String APPLICABLE_WAIVER_PENALTY = """
            FROM RecruitmentUserPenaltyEntity p
            WHERE p.userId = :userId AND p.penaltyType = 'NO_SHOW' AND p.liftedAt IS NULL
              AND (p.scopeType = com.mannschaft.app.recruitment.RecruitmentScopeType.GLOBAL
                   OR (p.scopeType = :scopeType AND p.scopeId = :scopeId))
            """;

    @Query("SELECT p.id " + APPLICABLE_WAIVER_PENALTY + " ORDER BY p.id")
    List<Long> findUnliftedWaiverPenaltyIds(
            @Param("userId") Long userId, @Param("scopeType") RecruitmentScopeType scopeType,
            @Param("scopeId") Long scopeId);

    @Query("SELECT p " + APPLICABLE_WAIVER_PENALTY + " AND p.expiresAt > :cutoff ORDER BY p.id")
    List<RecruitmentUserPenaltyEntity> findActiveWaiverPenalties(
            @Param("userId") Long userId, @Param("scopeType") RecruitmentScopeType scopeType,
            @Param("scopeId") Long scopeId, @Param("cutoff") LocalDateTime cutoff);

    @Modifying
    @Query("""
            UPDATE RecruitmentUserPenaltyEntity p SET p.liftedAt = :cutoff, p.liftedBy = :actorId,
                p.liftReason = com.mannschaft.app.recruitment.PenaltyLiftReason.NO_SHOW_WAIVER
            WHERE p.id = :penaltyId AND p.liftedAt IS NULL AND p.expiresAt > :cutoff
              AND EXISTS (SELECT s.id FROM RecruitmentPenaltySettingEntity s
                          WHERE s.id = p.triggeredBySettingId AND s.enabled = true
                            AND s.thresholdCount = :threshold AND s.thresholdPeriodDays = :windowDays)
            """)
    int liftForWaiver(
            @Param("penaltyId") Long penaltyId, @Param("actorId") Long actorId,
            @Param("cutoff") LocalDateTime cutoff, @Param("threshold") int threshold,
            @Param("windowDays") int windowDays);

    // 旧列の UTC 値はネイティブ SQL で取得し、新規履歴の Instant とは分けて扱う。
    @Query(value = """
            SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', MAX(lifted_at))
            FROM recruitment_user_penalties
            WHERE user_id = :targetId AND lifted_by = :actorId AND lift_reason = 'ADMIN_MANUAL'
            """, nativeQuery = true)
    Long findLatestLegacyManualLiftMicros(@Param("targetId") Long targetId, @Param("actorId") Long actorId);

    /** アクティブペナルティの取得（liftedAt IS NULL かつ expiresAt 未来）。 */
    @Query("""
            SELECT p FROM RecruitmentUserPenaltyEntity p
            WHERE p.userId = :userId
              AND p.scopeType = :scopeType
              AND ((:scopeId IS NULL AND p.scopeId IS NULL) OR p.scopeId = :scopeId)
              AND p.liftedAt IS NULL
              AND p.expiresAt > :now
            """)
    Optional<RecruitmentUserPenaltyEntity> findActivePenalty(
            @Param("userId") Long userId,
            @Param("scopeType") RecruitmentScopeType scopeType,
            @Param("scopeId") Long scopeId,
            @Param("now") LocalDateTime now);

    /** 行ロック付きでアクティブペナルティ取得（PESSIMISTIC_WRITE 用）。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT p FROM RecruitmentUserPenaltyEntity p
            WHERE p.userId = :userId
              AND p.scopeType = :scopeType
              AND ((:scopeId IS NULL AND p.scopeId IS NULL) OR p.scopeId = :scopeId)
              AND p.liftedAt IS NULL
              AND p.expiresAt > :now
            """)
    Optional<RecruitmentUserPenaltyEntity> findActivePenaltyForUpdate(
            @Param("userId") Long userId,
            @Param("scopeType") RecruitmentScopeType scopeType,
            @Param("scopeId") Long scopeId,
            @Param("now") LocalDateTime now);

    /** 一意制約上の未解除行を取得。期限切れ行は新規発動の前に解除する。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT p FROM RecruitmentUserPenaltyEntity p
            WHERE p.userId = :userId AND p.scopeType = :scopeType
              AND ((:scopeId IS NULL AND p.scopeId IS NULL) OR p.scopeId = :scopeId)
              AND p.liftedAt IS NULL
            """)
    Optional<RecruitmentUserPenaltyEntity> findUnliftedPenaltyForUpdate(
            @Param("userId") Long userId,
            @Param("scopeType") RecruitmentScopeType scopeType,
            @Param("scopeId") Long scopeId);

    /** 申込先に適用される全ペナルティが消える時刻。該当行がなければ null。 */
    @Query("""
            SELECT MAX(p.expiresAt) FROM RecruitmentUserPenaltyEntity p
            WHERE p.userId = :userId AND p.liftedAt IS NULL AND p.expiresAt > :now
              AND (p.scopeType = com.mannschaft.app.recruitment.RecruitmentScopeType.GLOBAL
                   OR (p.scopeType = :scopeType AND p.scopeId = :scopeId))
            """)
    LocalDateTime findApplicableActivePenaltyExpiry(
            @Param("userId") Long userId,
            @Param("scopeType") RecruitmentScopeType scopeType,
            @Param("scopeId") Long scopeId,
            @Param("now") LocalDateTime now);

    /** 期限切れかつ未解除のペナルティを再計算バッチと同じ主キー順で取得する。 */
    @Query("""
            SELECT p FROM RecruitmentUserPenaltyEntity p
            WHERE p.liftedAt IS NULL
              AND p.expiresAt <= :now
            ORDER BY p.id ASC
            """)
    List<RecruitmentUserPenaltyEntity> findExpiredPenalties(@Param("now") LocalDateTime now);

    /**
     * アクティブペナルティを <b>キーセットページング</b>（{@code id > cursor}）で id 昇順に取得する
     * （再計算バッチ用）。
     *
     * <p>このバッチはループ内で解除条件を満たした行の {@code liftedAt} をセットするため、
     * その行は次回の絞り込み（{@code liftedAt IS NULL}）から外れる。OFFSET ページングで
     * 「取得済み件数ぶん進める」方式にすると、母集合が縮んだ分だけ後続の行が
     * OFFSET の網から漏れて読み飛ばされる（解除すべきペナルティが解除されないまま残る）。
     * カーソルを直前チャンクの最終 {@code id} まで前進させることで、この読み飛ばしを防ぐ。</p>
     *
     * @param now      現在日時
     * @param cursor   直前チャンクの最終 ID（初回は 0）
     * @param pageable ページング情報（サイズのみ使用。ソートは本クエリで固定）
     */
    @Query("""
            SELECT p FROM RecruitmentUserPenaltyEntity p
            WHERE p.liftedAt IS NULL
              AND p.expiresAt > :now
              AND p.id > :cursor
            ORDER BY p.id ASC
            """)
    List<RecruitmentUserPenaltyEntity> findActivePenaltiesAfterId(
            @Param("now") LocalDateTime now,
            @Param("cursor") Long cursor,
            Pageable pageable);

    /** ユーザーの全ペナルティ履歴（マイページ用）。 */
    List<RecruitmentUserPenaltyEntity> findByUserIdOrderByCreatedAtDesc(Long userId);

    /** スコープ内のアクティブペナルティ一覧（管理者用）。 */
    @Query("""
            SELECT p FROM RecruitmentUserPenaltyEntity p
            WHERE ((p.scopeType = :scopeType AND p.scopeId = :scopeId)
                 OR (p.scopeType = com.mannschaft.app.recruitment.RecruitmentScopeType.GLOBAL
                     AND p.triggeredBySettingId IN
                         (SELECT s.id FROM RecruitmentPenaltySettingEntity s
                          WHERE s.scopeType = :scopeType AND s.scopeId = :scopeId)))
              AND p.liftedAt IS NULL
              AND p.expiresAt > :now
            ORDER BY p.createdAt DESC
            """)
    List<RecruitmentUserPenaltyEntity> findActivePenaltiesByScope(
            @Param("scopeType") RecruitmentScopeType scopeType,
            @Param("scopeId") Long scopeId,
            @Param("now") LocalDateTime now);
}
