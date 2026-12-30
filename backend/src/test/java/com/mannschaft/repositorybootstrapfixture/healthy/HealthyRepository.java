package com.mannschaft.repositorybootstrapfixture.healthy;

import com.mannschaft.repositorybootstrapfixture.model.BootstrapSampleEntity;
import org.springframework.data.jpa.repository.JpaRepository;

/** 正常な検体。 */
public interface HealthyRepository extends JpaRepository<BootstrapSampleEntity, Long> {
}
