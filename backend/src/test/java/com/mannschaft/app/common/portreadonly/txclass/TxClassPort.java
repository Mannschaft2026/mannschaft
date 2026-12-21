package com.mannschaft.app.common.portreadonly.txclass;

/** 推移先の Service のクラスに readOnly でない @Transactional（赤）。 */
public interface TxClassPort {
    java.util.Set<Long> find(Long viewer);
}
