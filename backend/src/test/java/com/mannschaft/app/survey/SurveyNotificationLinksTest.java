package com.mannschaft.app.survey;

import com.mannschaft.app.common.NameResolverService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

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

    // ---- CMP-261206-0224: FE は scopeSlug に slug しか受け付けない。内部 ID を入れると開けない URL になる ----

    @Test
    @DisplayName("slug が無い（null・空白）場合はスコープ無しの遷移先にする（内部 ID を入れない）")
    void slug無しはスコープ無し() {
        assertThat(SurveyNotificationLinks.detail(5L, "ORGANIZATION", null)).isEqualTo("/surveys/5");
        assertThat(SurveyNotificationLinks.detail(5L, "TEAM", " ")).isEqualTo("/surveys/5");
    }

    @Test
    @DisplayName("slug を解決できないスコープ（削除済みなど）は内部 ID を scopeSlug に入れない")
    void slug解決不可は内部IDを入れない() {
        NameResolverService resolver = mock(NameResolverService.class);
        given(resolver.resolveScopeSlug("TEAM", 1L)).willReturn(null);

        String url = SurveyNotificationLinks.detail(resolver, 5L, "TEAM", 1L);

        assertThat(url).doesNotContain("scopeSlug=1");
        assertThat(url).isEqualTo("/surveys/5");
    }

    @Test
    @DisplayName("slug を解決できたスコープは slug で指定する")
    void slug解決() {
        NameResolverService resolver = mock(NameResolverService.class);
        given(resolver.resolveScopeSlug("ORGANIZATION", 4L)).willReturn("s-c6151c64");

        assertThat(SurveyNotificationLinks.detail(resolver, 5L, "ORGANIZATION", 4L))
                .isEqualTo("/surveys/5?scope=ORGANIZATION&scopeSlug=s-c6151c64");
    }
}
