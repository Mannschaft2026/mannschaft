package com.mannschaft.app.common.portreadonly.txmethod;

import org.springframework.transaction.annotation.Transactional;

/** メソッドに readOnly でない @Transactional（書き込みは無い）。 */
public class TxMethodService {
    @Transactional
    public java.util.Set<Long> read() {
        return java.util.Set.of();
    }
}
