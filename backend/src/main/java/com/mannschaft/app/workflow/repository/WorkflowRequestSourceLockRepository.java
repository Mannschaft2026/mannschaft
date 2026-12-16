package com.mannschaft.app.workflow.repository;

import com.mannschaft.app.workflow.entity.WorkflowRequestSourceLockEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

/**
 * ワークフロー申請の連携元ロック行（CMP-260909-2152 β2）のリポジトリ。
 *
 * <p>呼び出し側のトランザクション内で使う（{@code WorkflowRequestService#startOrResumeForSource}）。</p>
 */
public interface WorkflowRequestSourceLockRepository extends JpaRepository<WorkflowRequestSourceLockEntity, UUID> {

    /**
     * 連携元のロック行を作成する。既にあれば何も変えずに同じ行の排他ロックを取る。
     *
     * <p>{@code INSERT IGNORE} ではなく {@code ON DUPLICATE KEY UPDATE} にするのは、一意制約違反以外の失敗まで
     * 黙って握りつぶさないため。並行して同じ連携元を作成した側は先行 TX のコミットを待ってから既存行の更新側へ回り、
     * 一意制約違反を呼び出し側へ漏らさない（違反で TX を rollback-only にしない）。</p>
     *
     * @param id         新規作成時の行 ID（UUIDv7 の 16 バイト）
     * @param sourceType 連携元種別
     * @param sourceId   連携元 ID
     */
    @Modifying(flushAutomatically = true)
    @Query(value = "INSERT INTO workflow_request_source_locks (id, source_type, source_id) VALUES (:id, :sourceType, :sourceId) "
            + "ON DUPLICATE KEY UPDATE source_id = source_id", nativeQuery = true)
    int insertOrTouch(@Param("id") byte[] id, @Param("sourceType") String sourceType, @Param("sourceId") Long sourceId);

    /** 連携元のロック行を排他ロックで読む（同じ連携元の起票・提出再開をここで直列化する）。 */
    @Query(value = "SELECT source_id FROM workflow_request_source_locks WHERE source_type = :sourceType "
            + "AND source_id = :sourceId FOR UPDATE", nativeQuery = true)
    List<Long> lockBySource(@Param("sourceType") String sourceType, @Param("sourceId") Long sourceId);
}
