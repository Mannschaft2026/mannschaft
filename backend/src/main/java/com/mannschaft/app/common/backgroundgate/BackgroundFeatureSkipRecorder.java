package com.mannschaft.app.common.backgroundgate;

import com.mannschaft.app.admin.api.BackgroundFeatureSkipRecorderApi;
import com.mannschaft.app.common.annotation.TransitionalBridge;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 既存の記録呼び出しを維持する互換橋渡し。 */
@Component
@RequiredArgsConstructor
@TransitionalBridge(reason = "既存のバッチ停止記録の呼び出し元との互換性を維持するため", removalLane = "L5")
public class BackgroundFeatureSkipRecorder {
    private final BackgroundFeatureSkipRecorderApi api;

    public boolean recordIfStateChanged(String jobName, boolean skipped, String reason) {
        return api.recordIfStateChanged(jobName, skipped, reason);
    }
}
