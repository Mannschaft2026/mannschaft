package com.mannschaft.app.common.portreadonly.txmethod;

/** 既存の門の拡張（AC-41）: 門から推移的に readOnly でない @Transactional の Service へ到達する（赤）。 */
public class TxThroughServiceGate {
    private final TxMethodService service;

    public TxThroughServiceGate(TxMethodService service) {
        this.service = service;
    }

    public java.util.Set<Long> check(Long viewer) {
        return service.read();
    }
}
