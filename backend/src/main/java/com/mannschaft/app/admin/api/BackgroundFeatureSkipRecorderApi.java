package com.mannschaft.app.admin.api;

import com.mannschaft.app.admin.service.BackgroundFeatureSkipRecorder;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** バッチ停止状態の記録窓口。 */
@Service
@RequiredArgsConstructor
public final class BackgroundFeatureSkipRecorderApi {
    private final BackgroundFeatureSkipRecorder recorder;

    public boolean recordIfStateChanged(String jobName, boolean skipped, String reason) {
        return recorder.recordIfStateChanged(jobName, skipped, reason);
    }
}
