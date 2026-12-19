package com.mannschaft.app.common.portreadonly.write;

import com.mannschaft.app.common.portreadonly.repository.PortFixtureRepository;

/** Repository#save を呼ぶ実装。 */
public class WritePortXImpl implements WritePortX {
    private final PortFixtureRepository repository;

    public WritePortXImpl(PortFixtureRepository repository) {
        this.repository = repository;
    }

    @Override
    public java.util.Set<Long> find(Long viewer) {
        repository.save(viewer);
        return repository.findIds();
    }
}
