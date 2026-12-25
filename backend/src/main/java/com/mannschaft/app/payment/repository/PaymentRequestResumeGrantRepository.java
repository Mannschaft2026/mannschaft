package com.mannschaft.app.payment.repository;

import com.mannschaft.app.payment.entity.PaymentRequestResumeGrantEntity;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentRequestResumeGrantRepository extends JpaRepository<PaymentRequestResumeGrantEntity, UUID> {
    Optional<PaymentRequestResumeGrantEntity> findByAttemptIdAndClientKeyHash(UUID attemptId, String clientKeyHash);
}
