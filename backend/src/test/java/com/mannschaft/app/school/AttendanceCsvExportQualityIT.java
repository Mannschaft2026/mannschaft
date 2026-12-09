package com.mannschaft.app.school;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * 学校出欠 CSV エクスポート（{@code GET /api/v1/teams/{teamId}/attendance/export}）の品質 IT（CMP-261002-0802）。
 *
 * <p>実 Security 設定・実 MySQL（Testcontainers）・実 Spring MVC で、画面から入力されたコメントが
 * 表計算ソフトの式として解釈されない形で書き出されること、RFC 4180 で引用・エスケープされること、
 * 期間の逆転・上限超過が 400 になることを固定する。期間検証は認可の後に行うため、閲覧権の無い者には
 * 期間が不正でも 403 を返す（入力検証の結果で権限の有無を漏らさない）。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("学校出欠 CSV エクスポートの品質 IT（CMP-261002-0802）")
class AttendanceCsvExportQualityIT extends SchoolAttendanceAuthzFixture {

    private static final String EXPORT_URL = "/api/v1/teams/{t}/attendance/export";

    @BeforeEach
    void setUp() {
        seedWorld();
    }

    @Test
    @DisplayName("画面から入力した式・カンマ・引用符・改行入りのコメントは、無害化と RFC 4180 の引用で書き出される")
    void 式と特殊文字を含むコメントは無害化して引用される() throws Exception {
        auth(Actor.HOMEROOM);
        String comment = "=HYPERLINK(\"http://example.invalid\",\"x\"),SAZ\n2行目";
        MvcResult fix = mockMvc.perform(patch("/api/v1/teams/{t}/attendance/daily/{r}", teamAId, dailyAId)
                .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("comment", comment)))).andReturn();
        assertThat(fix.getResponse().getStatus()).isEqualTo(200);

        MvcResult csv = mockMvc.perform(get(EXPORT_URL, teamAId)
                .param("from", date.toString()).param("to", date.toString())).andReturn();

        assertThat(csv.getResponse().getStatus()).isEqualTo(200);
        String body = csv.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains(
                ",\"'=HYPERLINK(\"\"http://example.invalid\"\",\"\"x\"\"),SAZ\n2行目\"\r\n");
        assertThat(body).as("式の先頭が引用・無害化されずに現れてはならない").doesNotContain(",=HYPERLINK");
    }

    @Test
    @DisplayName("from が to より後なら 400（SCHOOL_EXPORT_DATE_RANGE_INVALID）")
    void 期間逆転は400() throws Exception {
        auth(Actor.HOMEROOM);
        MvcResult res = mockMvc.perform(get(EXPORT_URL, teamAId)
                .param("from", date.toString()).param("to", date.minusDays(1).toString())).andReturn();

        assertThat(res.getResponse().getStatus()).isEqualTo(400);
        assertThat(errorCode(res)).isEqualTo("SCHOOL_EXPORT_DATE_RANGE_INVALID");
    }

    @Test
    @DisplayName("期間が上限 366 日（両端含む）を超えると 400（SCHOOL_EXPORT_DATE_RANGE_TOO_LONG）、ちょうど 366 日は 200")
    void 期間上限超は400() throws Exception {
        auth(Actor.HOMEROOM);
        MvcResult tooLong = mockMvc.perform(get(EXPORT_URL, teamAId)
                .param("from", date.minusDays(366).toString()).param("to", date.toString())).andReturn();
        assertThat(tooLong.getResponse().getStatus()).isEqualTo(400);
        assertThat(errorCode(tooLong)).isEqualTo("SCHOOL_EXPORT_DATE_RANGE_TOO_LONG");

        MvcResult boundary = mockMvc.perform(get(EXPORT_URL, teamAId)
                .param("from", date.minusDays(365).toString()).param("to", date.toString())).andReturn();
        assertThat(boundary.getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("閲覧権の無い者には、期間が不正でも 400 ではなく 403 を返す（認可が先）")
    void 閲覧権なしは期間不正でも403() throws Exception {
        auth(Actor.PLAIN_MEMBER);
        MvcResult res = mockMvc.perform(get(EXPORT_URL, teamAId)
                .param("from", date.toString()).param("to", date.minusDays(1).toString())).andReturn();

        assertThat(res.getResponse().getStatus()).isEqualTo(403);
        assertThat(errorCode(res)).isEqualTo("COMMON_002");
    }

    private String errorCode(MvcResult res) throws Exception {
        JsonNode json = objectMapper.readTree(res.getResponse().getContentAsString(StandardCharsets.UTF_8));
        return json.path("error").path("code").asText();
    }
}
