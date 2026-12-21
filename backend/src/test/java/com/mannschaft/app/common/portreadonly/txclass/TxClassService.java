package com.mannschaft.app.common.portreadonly.txclass;

import org.springframework.transaction.annotation.Transactional;

/** クラスに readOnly でない @Transactional。 */
@Transactional
public class TxClassService {
    public java.util.Set<Long> read() {
        return java.util.Set.of();
    }
}
