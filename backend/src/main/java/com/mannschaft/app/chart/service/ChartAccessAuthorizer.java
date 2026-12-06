package com.mannschaft.app.chart.service;

import org.springframework.stereotype.Component;

/**
 * カルテの管理経路の認可（CMP-261205-2113）。試練用の骨組み（出陣で実装する）。
 */
@Component
public class ChartAccessAuthorizer {

    /** カルテの管理経路を要求する。 */
    public void requireManage(Long userId, Long teamId) {
        throw new UnsupportedOperationException("試練: 未実装");
    }
}
