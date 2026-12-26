package com.mannschaft.app.common.visibility.mapping;

import com.mannschaft.app.activity.ActivityVisibility;
import com.mannschaft.app.activity.api.ActivityVisibilityApi;
import com.mannschaft.app.common.annotation.TransitionalBridge;
import com.mannschaft.app.common.visibility.StandardVisibility;
import java.util.Set;
import java.util.stream.Collectors;

/** 旧呼び出し元向けの互換橋渡し。 */
@TransitionalBridge(reason = "既存の活動公開範囲写像の呼び出し元との互換性を維持するため", removalLane = "L5")
public final class ActivityVisibilityMapper {
    private ActivityVisibilityMapper() {
        throw new AssertionError("utility class");
    }

    public static StandardVisibility toStandard(ActivityVisibility v) {
        return ActivityVisibilityApi.toStandard(v.name());
    }

    public static Set<ActivityVisibility> toFunctional(Set<StandardVisibility> standardLevels) {
        return ActivityVisibilityApi.toFunctional(standardLevels).stream()
                .map(ActivityVisibility::valueOf)
                .collect(Collectors.toUnmodifiableSet());
    }
}
