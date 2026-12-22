package com.mannschaft.app.common.portreadonly.txcomposed;

/** 合成注釈の付いたメソッド。 */
public class TxComposedService {
    @WriteTx
    public java.util.Set<Long> read() {
        return java.util.Set.of();
    }
}
