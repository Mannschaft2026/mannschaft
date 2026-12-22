package com.mannschaft.app.common.portreadonly.txcomposed;

/** 推移先の Service に合成注釈経由の @Transactional（赤）。 */
public interface TxComposedPort {
    java.util.Set<Long> find(Long viewer);
}
