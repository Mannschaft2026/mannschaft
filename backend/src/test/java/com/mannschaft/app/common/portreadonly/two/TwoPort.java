package com.mannschaft.app.common.portreadonly.two;

/** 実装が 2 件のポート（赤）。 */
public interface TwoPort {
    java.util.Set<Long> find(Long viewer);
}
