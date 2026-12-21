package com.mannschaft.app.recruitment.repository;

import com.mannschaft.app.recruitment.entity.RecruitmentNoShowWaiverRecordEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface RecruitmentNoShowWaiverRecordRepository extends JpaRepository<RecruitmentNoShowWaiverRecordEntity, UUID> {
}
