package com.mannschaft.app.common.portreadonly.zero;

/** 実装が 0 件のポート（赤）。 */
public interface ZeroPort {
    java.util.Set<Long> find(Long viewer);
}
