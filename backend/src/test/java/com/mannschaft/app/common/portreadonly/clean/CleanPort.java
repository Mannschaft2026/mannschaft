package com.mannschaft.app.common.portreadonly.clean;

/** 読み取りだけのポート（合格する）。 */
public interface CleanPort {
    java.util.Set<Long> find(Long viewer);
}
