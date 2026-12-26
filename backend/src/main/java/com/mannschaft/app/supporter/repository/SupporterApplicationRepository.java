package com.mannschaft.app.supporter.repository;

import com.mannschaft.app.supporter.SupporterApplicationStatus;
import com.mannschaft.app.supporter.entity.SupporterApplicationEntity;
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

    /**
     * 承認・却下の対象の {@code (id, userId)} を、要求のスコープで絞って読む（CMP-261010-1128 §2.3。スカラーの投影 1 本で、
     * 申請の実体を永続化コンテキストへ載せない）。不在・他スコープの ID は結果に含まれない。
     *
     * @param ids       申請 ID（空にしないこと）
     * @param scopeType TEAM または ORGANIZATION
     * @param scopeId   チーム ID または組織 ID
     * @return 投影
     */
    @Query("SELECT a.id AS id, a.userId AS userId FROM SupporterApplicationEntity a "
            + "WHERE a.id IN :ids AND a.scopeType = :scopeType AND a.scopeId = :scopeId")
    List<SupporterApplicantView> findApplicantsByIdInAndScope(@Param("ids") java.util.Collection<Long> ids,
                                                              @Param("scopeType") String scopeType,
                                                              @Param("scopeId") Long scopeId);

    /**
     * 承認・却下の対象の申請行を、要求のスコープで絞って {@code FOR UPDATE} で読む（CMP-261010-1128 §2.3 手順 3。ID 昇順の 1 本）。
     * ロック読みは分離レベルに関わらず最新のコミット済みの値を読む。同じ取引でこれより前に申請の実体を読まないこと
     * （永続化コンテキストの古い実体が返り、ロック読みの値で上書きされない）。
     *
     * @param ids       申請 ID（投影にある ID だけ。空にしないこと）
     * @param scopeType TEAM または ORGANIZATION
     * @param scopeId   チーム ID または組織 ID
     * @return ロックした申請行
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM SupporterApplicationEntity a "
            + "WHERE a.id IN :ids AND a.scopeType = :scopeType AND a.scopeId = :scopeId ORDER BY a.id")
    List<SupporterApplicationEntity> lockAllByIdInAndScope(@Param("ids") java.util.Collection<Long> ids,
                                                           @Param("scopeType") String scopeType,
                                                           @Param("scopeId") Long scopeId);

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
