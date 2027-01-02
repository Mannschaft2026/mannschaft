package com.mannschaft.app.common.visibility.mapping;

import com.mannschaft.app.activity.ActivityStatus;
import com.mannschaft.app.activity.api.ActivityVisibilityApi;
import com.mannschaft.app.common.annotation.TransitionalBridge;
import com.mannschaft.app.common.visibility.ContentStatus;

/** 旧呼び出し元向けの互換橋渡し。 */
@TransitionalBridge(reason = "既存の活動状態写像の呼び出し元との互換性を維持するため", removalLane = "L5")
public final class ActivityStatusMapper {
    private ActivityStatusMapper() {
        throw new AssertionError("utility class");
    }

    public static ContentStatus toContentStatus(ActivityStatus status) {
        return ActivityVisibilityApi.toContentStatus(status == null ? null : status.name());
    }
}
