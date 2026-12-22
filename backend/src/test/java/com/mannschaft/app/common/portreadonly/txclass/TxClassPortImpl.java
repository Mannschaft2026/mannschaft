package com.mannschaft.app.common.portreadonly.txclass;

/** 唯一の実装。 */
public class TxClassPortImpl implements TxClassPort {
    private final TxClassService service;

    public TxClassPortImpl(TxClassService service) {
        this.service = service;
    }

    @Override
    public java.util.Set<Long> find(Long viewer) {
        return service.read();
    }
}
