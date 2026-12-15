package com.mannschaft.app.moderation.person;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import java.time.LocalDateTime;
import java.util.UUID;

/** 人通報に対する操作履歴。 */
@Entity
@Table(name = "person_report_history")
@Getter
@Setter
public class PersonReportHistoryEntity extends UuidV7Entity {
    @Column(nullable = false) private UUID reportId;
    private Long actorUserId;
    @Column(nullable = false, length = 24) private String action;
    @Column(nullable = false) private LocalDateTime createdAt;
    @Column(nullable = false) private LocalDateTime updatedAt;
}
