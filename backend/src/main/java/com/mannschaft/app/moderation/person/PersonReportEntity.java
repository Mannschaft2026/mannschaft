package com.mannschaft.app.moderation.person;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;
import java.time.LocalDateTime;

/** スコープ管理者宛ての人通報。 */
@Entity
@Table(name = "person_reports", uniqueConstraints = @UniqueConstraint(name = "uq_person_reports_active", columnNames = "active_key"))
@Getter
@Setter
public class PersonReportEntity extends UuidV7Entity {
    @Column(nullable = false, length = 20) private String scopeType;
    @Column(nullable = false) private Long scopeId;
    private Long reporterUserId;
    private Long targetUserId;
    @Column(length = 32) private String reason;
    @Column(length = 1000) private String description;
    @Column(nullable = false, length = 24) private String status;
    @Column(nullable = false) private LocalDateTime createdAt;
    @Column(nullable = false) private LocalDateTime updatedAt;
    private LocalDateTime reviewedAt;
    @Column(name = "active_key", length = 200, insertable = false, updatable = false,
            columnDefinition = "varchar(200) generated always as (case when status = 'OPEN' and reporter_user_id is not null and target_user_id is not null then concat(scope_type, ':', scope_id, ':', reporter_user_id, ':', target_user_id) else null end) stored")
    private String activeKey;
}
