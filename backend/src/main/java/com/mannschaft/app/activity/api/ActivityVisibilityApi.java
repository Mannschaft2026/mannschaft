package com.mannschaft.app.activity.api;

import com.mannschaft.app.activity.ActivityStatus;
import com.mannschaft.app.activity.ActivityVisibility;
import com.mannschaft.app.activity.visibility.mapping.ActivityStatusMapper;
import com.mannschaft.app.activity.visibility.mapping.ActivityVisibilityMapper;
import com.mannschaft.app.common.visibility.ContentStatus;
import com.mannschaft.app.common.visibility.StandardVisibility;
import java.util.Set;
import java.util.stream.Collectors;

/** 活動記録の状態と公開範囲を共通の可視性へ変換する窓口。 */
public final class ActivityVisibilityApi {
    private ActivityVisibilityApi() {
        throw new AssertionError("utility class");
    }

    /** 状態の enum 名を受け取る。null は非表示とする。 */
    public static ContentStatus toContentStatus(String status) {
        return ActivityStatusMapper.toContentStatus(status == null ? null : ActivityStatus.valueOf(status));
    }

    /** 公開範囲の enum 名を受け取る。 */
    public static StandardVisibility toStandard(String visibility) {
        return ActivityVisibilityMapper.toStandard(ActivityVisibility.valueOf(visibility));
    }

    /** 対応する公開範囲の enum 名を変更不能な集合で返す。 */
    public static Set<String> toFunctional(Set<StandardVisibility> standardLevels) {
        return ActivityVisibilityMapper.toFunctional(standardLevels).stream()
                .map(Enum::name)
                .collect(Collectors.toUnmodifiableSet());
    }
}
