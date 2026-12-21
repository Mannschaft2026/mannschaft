package com.mannschaft.app.shift;

import com.mannschaft.app.shift.service.ShiftHourlyRateAuthorizer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** CMP-261014-1423: 時給履歴を保持し、未使用の削除入口を残さない。 */
class ShiftHourlyRateNoDeleteTest {

    @Test
    @DisplayName("時給の削除ファサードは提供しない")
    void 時給の削除ファサードは提供しない() {
        assertThatThrownBy(() -> Class.forName("com.mannschaft.app.shift.service.ShiftHourlyRateDeletionFacade"))
                .isInstanceOf(ClassNotFoundException.class);
    }

    @Test
    @DisplayName("時給の削除専用の認可入口は提供しない")
    void 時給の削除専用の認可入口は提供しない() {
        assertThat(ShiftHourlyRateAuthorizer.class.getDeclaredMethods())
                .extracting(java.lang.reflect.Method::getName)
                .doesNotContain("checkHourlyRateDeleteAccess");
    }
}
