package com.mannschaft.app.common.portreadonly.txmethod;

/** 推移先の Service のメソッドに readOnly でない @Transactional（赤）。 */
public interface TxMethodPort {
    java.util.Set<Long> find(Long viewer);
}
