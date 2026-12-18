package com.mannschaft.app.common.portreadonly.write;

/** 実装に書き込みを混ぜたポート（赤）。 */
public interface WritePortX {
    java.util.Set<Long> find(Long viewer);
}
