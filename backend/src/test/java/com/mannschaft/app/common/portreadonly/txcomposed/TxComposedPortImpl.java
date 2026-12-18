package com.mannschaft.app.common.portreadonly.txcomposed;

/** 唯一の実装。 */
public class TxComposedPortImpl implements TxComposedPort {
    private final TxComposedService service;

    public TxComposedPortImpl(TxComposedService service) {
        this.service = service;
    }

    @Override
    public java.util.Set<Long> find(Long viewer) {
        return service.read();
    }
}
