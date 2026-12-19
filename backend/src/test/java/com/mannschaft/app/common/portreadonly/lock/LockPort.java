package com.mannschaft.app.common.portreadonly.lock;

/** 推移先に悲観ロック（赤）。 */
public interface LockPort {
    java.util.Set<Long> find(Long viewer);
}
