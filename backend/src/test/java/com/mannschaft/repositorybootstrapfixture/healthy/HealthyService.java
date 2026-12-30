package com.mannschaft.repositorybootstrapfixture.healthy;

/** Repository を注入されて使う側の検体。 */
public class HealthyService {

    private final HealthyRepository repository;

    public HealthyService(HealthyRepository repository) {
        this.repository = repository;
    }

    public long count() {
        return repository.count();
    }
}
