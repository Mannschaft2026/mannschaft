package com.mannschaft.app.activity.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mannschaft.app.activity.ActivityStatus;
import com.mannschaft.app.activity.ActivityVisibility;
import com.mannschaft.app.common.visibility.ContentStatus;
import com.mannschaft.app.common.visibility.StandardVisibility;
import com.mannschaft.app.common.visibility.mapping.ActivityStatusMapper;
import com.mannschaft.app.common.visibility.mapping.ActivityVisibilityMapper;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ActivityVisibilityApiTest {
    @Test
    void 状態とnullの互換性() {
        assertThat(ActivityStatusMapper.toContentStatus(ActivityStatus.DRAFT)).isEqualTo(ContentStatus.DRAFT);
        assertThat(ActivityStatusMapper.toContentStatus(ActivityStatus.PUBLISHED)).isEqualTo(ContentStatus.PUBLISHED);
        assertThat(ActivityStatusMapper.toContentStatus(null)).isEqualTo(ContentStatus.DELETED);
        assertThat(ActivityVisibilityApi.toContentStatus(null)).isEqualTo(ContentStatus.DELETED);
        assertThatThrownBy(() -> ActivityVisibilityApi.toContentStatus("UNKNOWN"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 公開範囲の往復とnull() {
        for (ActivityVisibility value : ActivityVisibility.values()) {
            var standard = ActivityVisibilityMapper.toStandard(value);
            assertThat(ActivityVisibilityApi.toStandard(value.name())).isEqualTo(standard);
            assertThat(ActivityVisibilityApi.toFunctional(Set.of(standard))).containsExactly(value.name());
            assertThat(ActivityVisibilityMapper.toFunctional(Set.of(standard))).containsExactly(value);
        }
        assertThatThrownBy(() -> ActivityVisibilityMapper.toStandard(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ActivityVisibilityApi.toStandard("UNKNOWN")).isInstanceOf(IllegalArgumentException.class);
        assertThat(ActivityVisibilityApi.toFunctional(null)).isEmpty();
        assertThat(ActivityVisibilityMapper.toFunctional(null)).isEmpty();
        var levels = new HashSet<StandardVisibility>();
        levels.add(null);
        levels.add(StandardVisibility.CUSTOM);
        assertThat(ActivityVisibilityMapper.toFunctional(levels)).isEmpty();
    }

    @Test
    void 逆写像の集合は変更不能() {
        var levels = Set.of(StandardVisibility.PUBLIC, StandardVisibility.MEMBERS_AND_ABOVE);
        assertThatThrownBy(() -> ActivityVisibilityMapper.toFunctional(levels).clear())
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> ActivityVisibilityApi.toFunctional(levels).clear())
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
