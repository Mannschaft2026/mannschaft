package com.mannschaft.app.supportaccess.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("閲覧記録のパスの匿名化（退会30日後・本人リソース ID を伏せる）")
class SupportAccessPathRedactorTest {

    @Test
    @DisplayName("数字だけのセグメントと UUID のセグメントを {id} にし、それ以外の語は残す")
    void redactsNumericAndUuidSegments() {
        assertThat(SupportAccessPathRedactor.redact("/api/v1/teams/3/schedules/55"))
                .isEqualTo("/api/v1/teams/{id}/schedules/{id}");
        assertThat(SupportAccessPathRedactor.redact("/api/v1/me/charts/0190f3a2-7b1c-7d4e-9a10-1234567890ab/photos"))
                .isEqualTo("/api/v1/me/charts/{id}/photos");
        assertThat(SupportAccessPathRedactor.redact("/api/v1/users/me/profile")).isEqualTo("/api/v1/users/me/profile");
    }

    @Test
    @DisplayName("null・空・ID の無いパスはそのまま（null は null）")
    void keepsPathsWithoutIds() {
        assertThat(SupportAccessPathRedactor.redact(null)).isNull();
        assertThat(SupportAccessPathRedactor.redact("")).isEmpty();
        assertThat(SupportAccessPathRedactor.redact("/api/v1/me")).isEqualTo("/api/v1/me");
    }

    @Test
    @DisplayName("末尾スラッシュ・巨大な数字・大文字 UUID も伏せる")
    void handlesEdgeShapes() {
        assertThat(SupportAccessPathRedactor.redact("/api/v1/users/42/")).isEqualTo("/api/v1/users/{id}/");
        assertThat(SupportAccessPathRedactor.redact("/api/v1/users/99999999999999999999999"))
                .isEqualTo("/api/v1/users/{id}");
        assertThat(SupportAccessPathRedactor.redact("/x/0190F3A2-7B1C-7D4E-9A10-1234567890AB"))
                .isEqualTo("/x/{id}");
    }
}
