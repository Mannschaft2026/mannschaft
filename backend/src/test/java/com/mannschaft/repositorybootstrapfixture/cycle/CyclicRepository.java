package com.mannschaft.repositorybootstrapfixture.cycle;

import com.mannschaft.repositorybootstrapfixture.model.BootstrapSampleEntity;
import org.springframework.data.jpa.repository.JpaRepository;

/** 自分の拡張実装から {@link CyclicService} を経て自分へ戻る Repository の検体。 */
public interface CyclicRepository extends JpaRepository<BootstrapSampleEntity, Long>, CyclicFragment {
}
