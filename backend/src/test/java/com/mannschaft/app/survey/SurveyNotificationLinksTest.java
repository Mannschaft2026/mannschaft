package com.mannschaft.app.survey;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("SurveyNotificationLinks 単体テスト")
class SurveyNotificationLinksTest {

    @Test
    @DisplayName("アンケート詳細ページが受け付けるクエリ（scope・scopeSlug）が付く")
    void 詳細の遷移先() {
        assertThat(SurveyNotificationLinks.detail(5L, "TEAM", "my-team"))
                .isEqualTo("/surveys/5?scope=TEAM&scopeSlug=my-team");
    }

    @Test
    @DisplayName("slug の値は URL エンコードされる")
    void slugはエンコードされる() {
        assertThat(SurveyNotificationLinks.detail(5L, "ORGANIZATION", "a&b"))
                .isEqualTo("/surveys/5?scope=ORGANIZATION&scopeSlug=a%26b");
    }
}
