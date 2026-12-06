package com.mannschaft.app.chart.service;

import com.mannschaft.app.chart.dto.MyChartDetailResponse;
import org.springframework.stereotype.Component;

/**
 * マイカルテ詳細（顧客本人向け）の組み立て（CMP-261205-2113）。試練用の骨組み（出陣で実装する）。
 */
@Component
public class ChartMyFacade {

    /** 本人かつ共有済みのカルテ詳細を返す。 */
    public MyChartDetailResponse getMyChart(Long userId, Long chartId) {
        throw new UnsupportedOperationException("試練: 未実装");
    }
}
