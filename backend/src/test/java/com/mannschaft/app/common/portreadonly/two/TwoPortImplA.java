package com.mannschaft.app.common.portreadonly.two;

/** 実装 1。 */
public class TwoPortImplA implements TwoPort {
    @Override
    public java.util.Set<Long> find(Long viewer) {
        return java.util.Set.of();
    }
}
