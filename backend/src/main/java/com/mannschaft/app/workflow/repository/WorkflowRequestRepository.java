package com.mannschaft.app.workflow.repository;

import com.mannschaft.app.workflow.WorkflowStatus;
import com.mannschaft.app.workflow.entity.WorkflowRequestEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * ワークフロー申請リポジトリ。
 */
public interface WorkflowRequestRepository extends JpaRepository<WorkflowRequestEntity, Long> {

    /** {@link #findRequestedByOrAssignedTo} の本体と件数で共有する条件。 */
    String REQUESTED_BY_OR_ASSIGNED_TO = "where r.scopeType = :scopeType and r.scopeId = :scopeId "
            + "and (:status is null or r.status = :status) "
            + "and (r.requestedBy = :userId or exists (select 1 from WorkflowRequestApproverEntity a, "
            + "WorkflowRequestStepEntity s where s.id = a.requestStepId and s.requestId = r.id "
            + "and a.approverUserId = :userId))";

    /**
     * スコープ内の全申請をページング取得する（管理者の一覧用）。
     */
    Page<WorkflowRequestEntity> findByScopeTypeAndScopeIdOrderByCreatedAtDescIdDesc(
            String scopeType, Long scopeId, Pageable pageable);

    /**
     * スコープ内の全申請をステータスでフィルタしてページング取得する（管理者の一覧用）。
     */
    Page<WorkflowRequestEntity> findByScopeTypeAndScopeIdAndStatusOrderByCreatedAtDescIdDesc(
            String scopeType, Long scopeId, WorkflowStatus status, Pageable pageable);

    /**
     * スコープ内の申請のうち、利用者が申請した、またはどれかのステップの承認者に登録された申請だけをページング取得する
     * （管理者以外の一覧用）。総件数も同じ条件で数える。複数のステップの承認者でも 1 件になるよう EXISTS で絞る。
     *
     * @param status 絞り込むステータス（null なら全件）
     */
    @Query(value = "select r from WorkflowRequestEntity r " + REQUESTED_BY_OR_ASSIGNED_TO
            + " order by r.createdAt desc, r.id desc",
            countQuery = "select count(r) from WorkflowRequestEntity r " + REQUESTED_BY_OR_ASSIGNED_TO)
    Page<WorkflowRequestEntity> findRequestedByOrAssignedTo(@Param("scopeType") String scopeType,
                                                            @Param("scopeId") Long scopeId,
                                                            @Param("userId") Long userId,
                                                            @Param("status") WorkflowStatus status,
                                                            Pageable pageable);

    /**
     * ユーザーの申請一覧を取得する。
     */
    List<WorkflowRequestEntity> findByRequestedByOrderByCreatedAtDesc(Long requestedBy);

    /**
     * ユーザーの申請一覧をページング取得する（F05.6 Phase 11 第二陣 2-γ: GET /workflow-requests/me 用）。
     */
    Page<WorkflowRequestEntity> findByRequestedByOrderByCreatedAtDesc(Long requestedBy, Pageable pageable);

    /**
     * ユーザーの申請一覧をステータスでフィルタしてページング取得する（F05.6 Phase 11 第二陣 2-γ: GET /workflow-requests/me 用）。
     */
    Page<WorkflowRequestEntity> findByRequestedByAndStatusOrderByCreatedAtDesc(
            Long requestedBy, WorkflowStatus status, Pageable pageable);

    /**
     * ユーザーが申請した申請のうち、チームスコープの ID（重複なし）。マイ申請に親チーム上限を一括で掛けるための母集団
     * （scope_type は URL 由来の {@code teams} とバッチ由来の正準形が混在するため大小文字を無視して見る）。
     */
    @Query("select distinct r.scopeId from WorkflowRequestEntity r where r.requestedBy = :userId "
            + "and lower(r.scopeType) in ('teams', 'team')")
    List<Long> findTeamScopeIdsByRequestedBy(@Param("userId") Long userId);

    /**
     * マイ申請をページング取得する。親チーム上限を越えるチームの申請を除く（総件数・ページングも除いた母集団で数える）。
     * 空の {@code excludedTeamIds} は不可（呼び出し側が番兵値を入れる）。
     */
    @Query(value = "select r from WorkflowRequestEntity r where r.requestedBy = :userId "
            + "and not (lower(r.scopeType) in ('teams', 'team') and r.scopeId in :excludedTeamIds) "
            + "order by r.createdAt desc, r.id desc",
            countQuery = "select count(r) from WorkflowRequestEntity r where r.requestedBy = :userId "
                    + "and not (lower(r.scopeType) in ('teams', 'team') and r.scopeId in :excludedTeamIds)")
    Page<WorkflowRequestEntity> findMineExcludingTeams(@Param("userId") Long userId,
                                                        @Param("excludedTeamIds") Collection<Long> excludedTeamIds,
                                                        Pageable pageable);

    /**
     * {@link #findMineExcludingTeams} のステータス絞り込み版。
     */
    @Query(value = "select r from WorkflowRequestEntity r where r.requestedBy = :userId and r.status = :status "
            + "and not (lower(r.scopeType) in ('teams', 'team') and r.scopeId in :excludedTeamIds) "
            + "order by r.createdAt desc, r.id desc",
            countQuery = "select count(r) from WorkflowRequestEntity r where r.requestedBy = :userId "
                    + "and r.status = :status "
                    + "and not (lower(r.scopeType) in ('teams', 'team') and r.scopeId in :excludedTeamIds)")
    Page<WorkflowRequestEntity> findMineByStatusExcludingTeams(@Param("userId") Long userId,
                                                                @Param("status") WorkflowStatus status,
                                                                @Param("excludedTeamIds") Collection<Long> excludedTeamIds,
                                                                Pageable pageable);

    /**
     * 申請の行を排他ロック（FOR UPDATE）して最新の状態で取得する。同じ申請への承認判断を直列化する。
     *
     * <p>トランザクションの<b>最初の</b>照会として呼ぶこと。先に普通の SELECT を流すと、その時点のスナップショット
     * （REPEATABLE READ）が固定され、ロックを待った後の件数の集計に、待っている間に確定した他の承認者の判断が入らない。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM WorkflowRequestEntity r WHERE r.id = :id")
    Optional<WorkflowRequestEntity> findByIdForUpdate(@Param("id") Long id);

    /**
     * IDとスコープで申請を取得する。
     */
    Optional<WorkflowRequestEntity> findByIdAndScopeTypeAndScopeId(
            Long id, String scopeType, Long scopeId);

    /**
     * スコープ内のステータス別件数を取得する。
     */
    long countByScopeTypeAndScopeIdAndStatus(String scopeType, Long scopeId, WorkflowStatus status);

    /**
     * ソースタイプとソースIDで申請を取得する。
     */
    Optional<WorkflowRequestEntity> findBySourceTypeAndSourceId(String sourceType, Long sourceId);

    /**
     * 同じ連携元のシステム起票（申請者なし）でスコープ・雛形が一致する生存申請を古い順に取得する
     * （CMP-260909-2152 β2 {@code startOrResumeForSource}）。既存データに一意制約が無いため 2 件以上あり得る。
     */
    List<WorkflowRequestEntity> findBySourceTypeAndSourceIdAndScopeTypeAndScopeIdAndTemplateIdAndRequestedByIsNullOrderByIdAsc(
            String sourceType, Long sourceId, String scopeType, Long scopeId, Long templateId);
}
