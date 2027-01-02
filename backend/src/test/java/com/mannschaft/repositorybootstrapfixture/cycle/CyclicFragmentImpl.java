package com.mannschaft.repositorybootstrapfixture.cycle;

/** {@link CyclicFragment} の実装（Spring Data が名前で見つけて Bean にする）。 */
public class CyclicFragmentImpl implements CyclicFragment {

    private final CyclicService service;

    public CyclicFragmentImpl(CyclicService service) {
        this.service = service;
    }

    @Override
    public String describe() {
        return service.toString();
    }
}
