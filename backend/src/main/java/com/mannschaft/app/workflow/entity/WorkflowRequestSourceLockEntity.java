package com.mannschaft.app.workflow.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/**
 * ワークフロー申請の連携元ロック行（CMP-260909-2152 β2）。
 *
 * <p>{@code (source_type, source_id)} ごとに 1 行。{@link com.mannschaft.app.workflow.service.WorkflowRequestService#startOrResumeForSource}
 * が行を作成（既存なら同じ行）して行ロックを取り、同じ連携元の申請の起票・提出再開を直列化する。
 * 行の作成とロックはネイティブ SQL（{@code INSERT ... ON DUPLICATE KEY UPDATE}）で行うため、本 Entity は表の写像のみを持つ。
 * {@code created_at} は DB 既定値に任せて写像しない。</p>
 */
@Entity
@Table(name = "workflow_request_source_locks", uniqueConstraints =
        @UniqueConstraint(name = "uq_wrsl_source", columnNames = {"source_type", "source_id"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class WorkflowRequestSourceLockEntity extends UuidV7Entity {

    @Column(name = "source_type", nullable = false, length = 30)
    private String sourceType;

    @Column(name = "source_id", nullable = false)
    private Long sourceId;
}
