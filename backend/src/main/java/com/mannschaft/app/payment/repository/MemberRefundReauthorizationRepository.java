package com.mannschaft.app.payment.repository;

import com.mannschaft.app.payment.entity.MemberRefundReauthorizationEntity;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface MemberRefundReauthorizationRepository extends JpaRepository<MemberRefundReauthorizationEntity, UUID> {
    List<MemberRefundReauthorizationEntity> findByMemberRefundAttemptId(UUID attemptId);

    Optional<MemberRefundReauthorizationEntity> findByApprovalId(UUID approvalId);
}
