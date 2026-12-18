package com.mannschaft.app.common.portreadonly.txmethod;

/** 唯一の実装。 */
public class TxMethodPortImpl implements TxMethodPort {
    private final TxMethodService service;

    public TxMethodPortImpl(TxMethodService service) {
        this.service = service;
    }

    @Override
    public java.util.Set<Long> find(Long viewer) {
        return service.read();
    }
}
