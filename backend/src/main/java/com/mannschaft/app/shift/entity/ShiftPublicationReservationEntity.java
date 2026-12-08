package com.mannschaft.app.shift.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.annotations.Immutable;

import java.time.Instant;

/**
 * 公開変更が照合する予約の読み取りモデル。
 * 予算側が発行した試行IDを使い、挿入と終端の更新は予約サービスがSQLで管理する。
 */
@Entity
@Immutable
@Table(name = "shift_publication_reservations", uniqueConstraints = @UniqueConstraint(
        name = "uq_shift_publication_reservations_active_schedule_id", columnNames = "active_shift_schedule_id"))
public class ShiftPublicationReservationEntity extends UuidV7Entity {

    @Column(name = "shift_schedule_id", nullable = false, columnDefinition = "BIGINT UNSIGNED")
    private Long scheduleId;

    @Column(name = "publication_generation", nullable = false)
    private long publicationGeneration;

    @Column(length = 16, nullable = false)
    private String state;

    @Column(name = "active_shift_schedule_id", insertable = false, updatable = false, columnDefinition = """
            BIGINT UNSIGNED GENERATED ALWAYS AS (CASE WHEN state = 'ACTIVE' THEN shift_schedule_id ELSE NULL END) STORED
            """)
    private Long activeScheduleId;

    @Column(name = "created_at", nullable = false, columnDefinition = "DATETIME(6) DEFAULT CURRENT_TIMESTAMP(6)")
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false,
            columnDefinition = "DATETIME(6) DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)")
    private Instant updatedAt;

    protected ShiftPublicationReservationEntity() {
    }
}
