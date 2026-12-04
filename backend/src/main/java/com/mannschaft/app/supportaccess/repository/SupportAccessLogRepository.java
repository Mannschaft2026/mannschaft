package com.mannschaft.app.supportaccess.repository;

import com.mannschaft.app.supportaccess.entity.SupportAccessLogEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** F10.9 support_access_logs のリポジトリ。 */
public interface SupportAccessLogRepository extends JpaRepository<SupportAccessLogEntity, UUID> {

    List<SupportAccessLogEntity> findByTargetUserIdOrderByOccurredAtDesc(Long targetUserId);

    /** 本人向けの閲覧記録（新しい順・カーソルは occurredAt）。 */
    List<SupportAccessLogEntity> findByTargetUserIdAndOccurredAtBeforeOrderByOccurredAtDesc(
            Long targetUserId, Instant before, Pageable pageable);

    /** 本人向けの閲覧記録（grant を絞る）。 */
    List<SupportAccessLogEntity> findByTargetUserIdAndGrantIdAndOccurredAtBeforeOrderByOccurredAtDesc(
            Long targetUserId, UUID grantId, Instant before, Pageable pageable);

    List<SupportAccessLogEntity> findByGrantIdOrderByOccurredAtAsc(UUID grantId);

    /** 運営側の詳細（新しい順・カーソルは occurredAt）。 */
    List<SupportAccessLogEntity> findByGrantIdAndOccurredAtBeforeOrderByOccurredAtDesc(
            UUID grantId, Instant before, Pageable pageable);

    /** 退会30日後の匿名化の対象の射影（id と、route_pattern が無い行の request_path だけ読む）。 */
    interface AnonymizationTarget {
        UUID getId();

        String getRequestPath();
    }

    /**
     * 退会30日後の匿名化で、route_pattern が無い行（DENIED 行など）を id 順に最大 limit 件。
     * 匿名化した行は target_user_id が NULL になり本検索に掛からなくなるので、空になるまで繰り返し呼べる。
     */
    @Query("select l.id as id, l.requestPath as requestPath from SupportAccessLogEntity l "
            + "where l.targetUserId = :userId and l.routePattern is null order by l.id")
    List<AnonymizationTarget> findAnonymizationTargetsWithoutRoute(@Param("userId") Long userId, Pageable pageable);

    /**
     * 退会30日後の匿名化（route_pattern がある行）: 紐付け（target_user_id・grant_id）と scope_id を外し、
     * request_path を route_pattern（パス変数が {id} 等の名前に置き換わった形）にする。一括 UPDATE（1 文）。
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update SupportAccessLogEntity l set l.grantId = null, l.targetUserId = null, l.scopeId = null, "
            + "l.requestPath = l.routePattern where l.targetUserId = :userId and l.routePattern is not null")
    int anonymizeRoutedByTargetUserId(@Param("userId") Long userId);

    /**
     * 退会30日後の匿名化（route_pattern が無い行）: id 指定で紐付けと scope_id を外し、request_path を差し替える。
     * 行が保存期間の日次削除で既に消えていても 0 件更新になるだけで失敗しない。
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update SupportAccessLogEntity l set l.grantId = null, l.targetUserId = null, l.scopeId = null, "
            + "l.requestPath = :path where l.id in :ids")
    int anonymizeByIds(@Param("ids") java.util.Collection<UUID> ids, @Param("path") String path);

    /** 保存期間（1年）を過ぎた閲覧記録の物理削除。 */
    @Modifying
    @Query("delete from SupportAccessLogEntity l where l.occurredAt < :threshold")
    int deleteByOccurredAtBefore(@Param("threshold") Instant threshold);

    /** 拒否の記録用: grant が実在するなら本人（閲覧された側）の userId を返す。 */
    @Query("select g.targetUserId from SupportAccessGrantEntity g where g.id = :grantId")
    Optional<Long> findTargetUserIdByGrantId(@Param("grantId") UUID grantId);
}
