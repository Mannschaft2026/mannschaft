package com.mannschaft.repositorybootstrapfixture.brokenquery;

import com.mannschaft.repositorybootstrapfixture.model.BootstrapSampleEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

/** 存在しない属性を参照する、壊れた {@code @Query} の検体。 */
public interface BrokenQueryRepository extends JpaRepository<BootstrapSampleEntity, Long> {

    @Query("SELECT e FROM BootstrapSampleEntity e WHERE e.noSuchAttribute = 1")
    List<BootstrapSampleEntity> findByMissingAttribute();
}
