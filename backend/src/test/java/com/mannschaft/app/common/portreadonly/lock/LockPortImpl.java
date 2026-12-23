package com.mannschaft.app.common.portreadonly.lock;

import com.mannschaft.app.common.portreadonly.repository.PortFixtureRepository;

/** @Lock 付きの Repository メソッドを呼ぶ実装。 */
public class LockPortImpl implements LockPort {
    private final PortFixtureRepository repository;

    public LockPortImpl(PortFixtureRepository repository) {
        this.repository = repository;
    }

    @Override
    public java.util.Set<Long> find(Long viewer) {
        return repository.findLocked();
    }
}
