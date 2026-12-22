package com.mannschaft.app.common.portreadonly.clean;

import com.mannschaft.app.common.portreadonly.repository.PortFixtureRepository;
import org.springframework.transaction.annotation.Transactional;

/** readOnly の公開 Service。 */
@Transactional(readOnly = true)
public class CleanReadService {
    private final PortFixtureRepository repository;

    public CleanReadService(PortFixtureRepository repository) {
        this.repository = repository;
    }

    public java.util.Set<Long> read() {
        return repository.findIds();
    }
}
