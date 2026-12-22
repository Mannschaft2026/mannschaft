package com.mannschaft.app.supporter.repository;

import com.mannschaft.app.supporter.SupporterApplicationStatus;
import com.mannschaft.app.supporter.entity.SupporterApplicationEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * サポーター申請リポジトリ。
 */
public interface SupporterApplicationRepository extends JpaRepository<SupporterApplicationEntity, Long> {

    /**
     * スコープの全申請の 1 ページ分（全ステータス。created_at DESC, id DESC の安定した並び。CMP-261010-1127 AC-22）。
     * 件数は {@link #countByScopeTypeAndScopeId} で別に数える（ページの埋まり具合で COUNT の有無が変わらないよう、
     * 一覧の問い合わせ本数を常に一定にする）。
     */
    @Query("SELECT a FROM SupporterApplicationEntity a WHERE a.scopeType = :scopeType AND a.scopeId = :scopeId "
            + "ORDER BY a.createdAt DESC, a.id DESC")
    List<SupporterApplicationEntity> findPageByScope(@Param("scopeType") String scopeType,
                                                     @Param("scopeId") Long scopeId, Pageable pageable);

    /** スコープの指定状態の申請の 1 ページ分（created_at DESC, id DESC の安定した並び。CMP-261010-1127 AC-22）。 */
    @Query("SELECT a FROM SupporterApplicationEntity a WHERE a.scopeType = :scopeType AND a.scopeId = :scopeId "
            + "AND a.status = :status ORDER BY a.createdAt DESC, a.id DESC")
    List<SupporterApplicationEntity> findPageByScopeAndStatus(@Param("scopeType") String scopeType,
                                                              @Param("scopeId") Long scopeId,
                                                              @Param("status") SupporterApplicationStatus status,
                                                              Pageable pageable);

    /** スコープの全申請の件数（全ステータス）。 */
    long countByScopeTypeAndScopeId(String scopeType, Long scopeId);

    /** ユーザーのPEND申請を取得 */
    Optional<SupporterApplicationEntity> findByScopeTypeAndScopeIdAndUserIdAndStatus(
            String scopeType, Long scopeId, Long userId, SupporterApplicationStatus status);

    /** ユーザーの申請（ステータス問わず）を取得 */
    Optional<SupporterApplicationEntity> findByScopeTypeAndScopeIdAndUserId(
            String scopeType, Long scopeId, Long userId);

    /** 申請ID・スコープ種別・スコープIDで絞って取得（対象スコープ外の申請者をロック対象にしないため） */
    Optional<SupporterApplicationEntity> findByIdAndScopeTypeAndScopeId(
            Long id, String scopeType, Long scopeId);

    /** 申請ID群をスコープ種別・スコープIDで絞って取得 */
    java.util.List<SupporterApplicationEntity> findAllByIdInAndScopeTypeAndScopeId(
            java.util.Collection<Long> ids, String scopeType, Long scopeId);

    /**
     * スコープとユーザーの申請行がステータスを問わず存在するか（一意制約 {@code uq_supporter_app (scope_type, scope_id, user_id)}
     * と同じ単位。自己登録が申請を INSERT してよいかの判定に使う）。
     */
    boolean existsByScopeTypeAndScopeIdAndUserId(String scopeType, Long scopeId, Long userId);

    /** ユーザーがPEND申請中かどうか確認 */
    boolean existsByScopeTypeAndScopeIdAndUserIdAndStatus(
            String scopeType, Long scopeId, Long userId, SupporterApplicationStatus status);

    /** 非公開化フロー（CMP-261124-0159）: スコープの指定ステータスの申請数（COUNT 1 本）。 */
    long countByScopeTypeAndScopeIdAndStatus(String scopeType, Long scopeId, SupporterApplicationStatus status);

    /**
     * 非公開化フロー（CMP-261124-0159）: スコープの指定ステータスの申請を一括で別ステータスへ変える（UPDATE 1 本・件数に比例しない）。
     * 元のステータスを条件に持つため、再実行しても追加の変更は起きない（冪等）。
     *
     * @return 変更した申請の件数
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE SupporterApplicationEntity a SET a.status = :to, a.updatedAt = :now "
            + "WHERE a.scopeType = :scopeType AND a.scopeId = :scopeId AND a.status = :from")
    int updateStatusByScope(@Param("scopeType") String scopeType,
                            @Param("scopeId") Long scopeId,
                            @Param("from") SupporterApplicationStatus from,
                            @Param("to") SupporterApplicationStatus to,
                            @Param("now") LocalDateTime now);
}
