package com.mannschaft.repositorybootstrapfixture.cycle;

/** {@link CyclicRepository} を必要とする Service の検体。 */
public class CyclicService {

    private final CyclicRepository repository;

    public CyclicService(CyclicRepository repository) {
        this.repository = repository;
    }

    public long count() {
        return repository.count();
    }
}
