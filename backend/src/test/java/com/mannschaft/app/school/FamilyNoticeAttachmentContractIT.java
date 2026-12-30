package com.mannschaft.app.school;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.common.storage.R2StorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261227-2202 試練: 保護者の欠席・遅刻連絡は添付を受け付けず、保存済みのキーも署名しない契約（AC-13）。
 *
 * <p>実 Security フィルタ・実認可・実 MySQL・実コミットで観測し、差し替えるのは外部のオブジェクトストレージだけ。
 * {@code @MockitoBean R2StorageService} は既存 IT と同じ構成キーに揃える（コンテキストを増やさない）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261227-2202 欠席連絡の添付の閉鎖（AC-13）")
class FamilyNoticeAttachmentContractIT extends SchoolAttendanceAuthzFixture {

    private static final String STORED_KEYS = "[\"gallery/TEAM/1/album-1/photo-secret.jpg\",\"school/other.pdf\"]";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    /** 外部ストレージ（R2）の署名だけを差し替える。 */
    @MockitoBean private R2StorageService r2StorageService;

    private TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> seedWorld());
        jdbc.update("UPDATE teams SET template = 'CLASS' WHERE id = ?", teamAId);
        given(r2StorageService.generateDownloadUrl(anyString(), any(Duration.class)))
                .willAnswer(call -> "https://storage.test.invalid/get/" + call.getArgument(0));
    }

    @AfterEach
    void purge() {
        tx.executeWithoutResult(status -> purgeWorld());
    }

    /** 添付なしの表し方。 */
    enum NoAttachment { OMITTED, NULL, EMPTY }

    @ParameterizedTest(name = "{0}")
    @EnumSource(NoAttachment.class)
    @DisplayName("AC-13（回帰の守り）: 添付の項目なし・null・空配列なら従来どおり 201 で送れ、添付 URL は空")
    void AC13_添付なしの連絡は送れる(NoAttachment kind) throws Exception {
        Map<String, Object> body = notice();
        if (kind != NoAttachment.OMITTED) {
            body.put("attachedFileKeys", kind == NoAttachment.NULL ? null : List.of());
        }

        JsonNode data = data(submit(body, Actor.GUARDIAN), 201);

        assertNoUrls(data);
        assertThat(noticesOfTeamA()).isEqualTo(2);
        verifyNoInteractions(r2StorageService);
    }

    @ParameterizedTest(name = "添付キー=[{0}]")
    @ValueSource(strings = {"school/notice/own.jpg", "gallery/TEAM/1/album-1/photo-secret.jpg", ""})
    @DisplayName("AC-13: 添付キーがあれば 400 で、連絡は保存されず署名もしない")
    void AC13_添付ありの連絡は400で保存されない(String key) throws Exception {
        Map<String, Object> body = notice();
        body.put("attachedFileKeys", List.of(key));

        MvcResult result = submit(body, Actor.GUARDIAN);

        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(400);
        assertThat(noticesOfTeamA()).as("検体の1件から増えない").isEqualTo(1);
        verifyNoInteractions(r2StorageService);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"OUTSIDER", "PLAIN_MEMBER", "OTHER_TENANT_ADMIN", "SYSTEM_ADMIN"})
    @DisplayName("AC-13（回帰の守り）: ケアリンクの無い送信者は、添付があっても先に認可で 403")
    void AC13_認可で断る相手には添付より先に403を返す(Actor actor) throws Exception {
        Map<String, Object> body = notice();
        body.put("attachedFileKeys", List.of("school/notice/own.jpg"));

        MvcResult result = submit(body, actor);

        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(403);
        assertThat(noticesOfTeamA()).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-13（回帰の守り）: ケアリンクのある保護者でも、児童の在籍しないクラス宛ては添付より先に 403")
    void AC13_在籍しないクラス宛ては添付より先に403を返す() throws Exception {
        Map<String, Object> body = notice();
        body.put("teamId", teamBId);
        body.put("attachedFileKeys", List.of("school/notice/own.jpg"));

        assertThat(submit(body, Actor.GUARDIAN).getResponse().getStatus()).isEqualTo(403);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"確認", "反映", "担任一覧", "自分の履歴"})
    @DisplayName("AC-13: 保存済みの添付キーは、確認・反映・担任一覧・自分の履歴のどの応答でも署名せず空配列")
    void AC13_保存済みの添付キーはどの応答でも署名しない(String response) throws Exception {
        assertThat(jdbc.update("UPDATE family_attendance_notices SET attached_file_keys = ? WHERE id = ?", STORED_KEYS, noticeAId))
                .isEqualTo(1);

        JsonNode notice = switch (response) {
            case "確認" -> data(perform(post("/api/v1/teams/{t}/attendance/notices/{n}/acknowledge", teamAId, noticeAId),
                    Actor.HOMEROOM), 200);
            case "反映" -> data(perform(post("/api/v1/teams/{t}/attendance/notices/{n}/apply", teamAId, noticeAId),
                    Actor.HOMEROOM), 200);
            case "担任一覧" -> data(perform(get("/api/v1/teams/{t}/attendance/notices", teamAId)
                    .param("date", date.toString()), Actor.HOMEROOM), 200).path("records").get(0);
            default -> data(perform(get("/api/v1/me/attendance/notices").param("from", date.toString())
                    .param("to", date.toString()), Actor.GUARDIAN), 200).findParents("id").stream()
                    .filter(node -> node.path("id").asLong() == noticeAId).findFirst().orElseThrow();
        };

        assertThat(notice.path("id").asLong()).isEqualTo(noticeAId);
        assertNoUrls(notice);
        verifyNoInteractions(r2StorageService);
    }

    // ───────────────────────── 補助 ─────────────────────────

    private Map<String, Object> notice() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("teamId", teamAId);
        body.put("studentUserId", studentAId);
        body.put("attendanceDate", date.toString());
        body.put("noticeType", "ABSENCE");
        return body;
    }

    private MvcResult submit(Map<String, Object> body, Actor actor) throws Exception {
        return perform(post("/api/v1/me/attendance/notices").contentType(MediaType.APPLICATION_JSON).content(json(body)), actor);
    }

    private MvcResult perform(MockHttpServletRequestBuilder request, Actor actor) throws Exception {
        return mockMvc.perform(request.with(user(actors.get(actor).toString()))).andReturn();
    }

    private JsonNode data(MvcResult result, int status) throws Exception {
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(status);
        return objectMapper.readTree(body(result)).path("data");
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static void assertNoUrls(JsonNode notice) {
        assertThat(notice.path("attachedDownloadUrls").isArray()).as("添付 URL は配列").isTrue();
        assertThat(notice.path("attachedDownloadUrls")).as("添付 URL は空").isEmpty();
    }

    private int noticesOfTeamA() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM family_attendance_notices WHERE team_id = ?", Integer.class, teamAId);
    }
}
