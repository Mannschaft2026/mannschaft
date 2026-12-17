package com.mannschaft.app.moderation.person;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.UUID;

public interface PersonReportHistoryRepository extends JpaRepository<PersonReportHistoryEntity, UUID> {
    java.util.List<PersonReportHistoryEntity> findByReportIdOrderByCreatedAtAscIdAsc(UUID reportId);
}
