package com.mannschaft.app.common.portreadonly.clean;

/** 唯一の実装。readOnly の Service だけを経由する。 */
public class CleanPortImpl implements CleanPort {
    private final CleanReadService service;

    public CleanPortImpl(CleanReadService service) {
        this.service = service;
    }

    @Override
    public java.util.Set<Long> find(Long viewer) {
        return service.read();
    }
}
