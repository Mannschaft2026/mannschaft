package com.mannschaft.app.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.service.entity.ServiceRecordEntity;
import com.mannschaft.app.service.entity.ServiceRecordFieldEntity;
import com.mannschaft.app.service.entity.ServiceRecordSettingsEntity;
import com.mannschaft.app.service.entity.ServiceRecordValueEntity;
import com.mannschaft.app.service.repository.ServiceRecordRepository;
import com.mannschaft.app.service.repository.ServiceRecordSettingsRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.support.test.TeamScopeFixture;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * F07.1 サービス履歴の画面契約（実 Security・実 MySQL）。
 *
 * <ul>
 *   <li>応答の {@code memberName}（対象者の実名。利用者が居なければ null。一覧の照会は人数に比例しない）</li>
 *   <li>対象者がチームに MEMBER 種別で在籍していなければ 422 {@code SERVICE_RECORD_024}</li>
 *   <li>管理者以外には、ダッシュボード共有が有効なチームの、本人の確定済みの記録だけを見せる
 *       （見えない記録の詳細は存在しない記録と同じ 404。SYSTEM_ADMIN を特別扱いしない）</li>
 * </ul>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("F07.1 サービス履歴の画面契約（対象者名・対象者の検証・メンバー閲覧制限）")
class ServiceRecordBusinessScreenContractIT extends AbstractMySqlIntegrationTest {

    private static final Long MISSING_USER_ID = 999_999_999L;
    private static final String RECORDS = "/api/v1/teams/{teamId}/service-records";
    private static final String HISTORY = "/api/v1/teams/{teamId}/members/{userId}/service-history";
    private static final String MEMBER_NOT_ELIGIBLE = "SERVICE_RECORD_024";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private ServiceRecordRepository recordRepository;
    @Autowired private ServiceRecordSettingsRepository settingsRepository;
    @PersistenceContext private EntityManager em;

    @Autowired private PlatformTransactionManager transactionManager;
    private final List<TeamOrgFixtureHelper.CommittedTeam> committedTeams = new ArrayList<>();
    private TeamScopeFixture fx;

    @BeforeEach
    void setUp() {
        var teamA = TeamOrgFixtureHelper.commitTeam(transactionManager, em, "サービス業務画面 A");
        committedTeams.add(teamA);
        var teamB = TeamOrgFixtureHelper.commitTeam(transactionManager, em, "サービス業務画面 B");
        committedTeams.add(teamB);
        fx = new TeamScopeFixture(em, null, teamA.id(), teamB.id());
    }

    @AfterEach
    void cleanCommittedTeams() {
        committedTeams.forEach(team -> team.rollbackAndDelete(transactionManager, em));
    }

    // ── 対象者名 ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("memberName: 作成・詳細・更新・複製・一覧・メンバー履歴・自分の履歴の全応答に対象者の実名が入る")
    void memberName_inEveryResponse() throws Exception {
        enableDashboard(true);
        MvcResult created = call(fx.admin, json(post(RECORDS, fx.teamA), body(fx.member, "CONFIRMED")), 201);
        assertThat(string(created, "$.data.memberName")).isEqualTo("山田 太郎");
        Long id = longAt(created, "$.data.id");

        assertThat(string(call(fx.admin, get(RECORDS + "/{id}", fx.teamA, id), 200), "$.data.memberName"))
                .isEqualTo("山田 太郎");
        assertThat(string(call(fx.admin, get(RECORDS, fx.teamA), 200), "$.data[0].memberName"))
                .isEqualTo("山田 太郎");
        assertThat(string(call(fx.admin, get(HISTORY, fx.teamA, fx.member), 200), "$.data[0].memberName"))
                .isEqualTo("山田 太郎");
        assertThat(string(call(fx.member, get("/api/v1/service-records/me").param("teamId", fx.teamA.toString()), 200),
                "$.data[0].memberName")).isEqualTo("山田 太郎");
        assertThat(string(call(fx.admin, json(post(RECORDS + "/{id}/duplicate", fx.teamA, id), Map.of()), 201),
                "$.data.memberName")).isEqualTo("山田 太郎");
        MvcResult updated = call(fx.admin, json(put(RECORDS + "/{id}", fx.teamA, id), body(fx.otherMember, null)), 200);
        assertThat(string(updated, "$.data.memberName")).isEqualTo("佐藤 花子");
        assertThat(longAt(updated, "$.data.memberUserId")).isEqualTo(fx.otherMember);
    }

    @Test
    @DisplayName("memberName: 利用者が居ない記録は、項目を持ったまま null になる（一覧も詳細も失敗しない）")
    void memberName_missingUser_isNull() throws Exception {
        Long id = persist(MISSING_USER_ID, ServiceRecordStatus.CONFIRMED, "対象者なし");
        for (MvcResult result : List.of(call(fx.admin, get(RECORDS + "/{id}", fx.teamA, id), 200),
                call(fx.admin, get(RECORDS, fx.teamA), 200))) {
            assertThat(text(result)).contains("\"memberName\":null");
        }
    }

    @Test
    @DisplayName("memberName: 一覧の利用者の照会は、対象者の人数が増えても増えない")
    void memberName_noNPlusOne() throws Exception {
        persist(fx.member, ServiceRecordStatus.CONFIRMED, "1人目");
        int one = userSelects();
        persist(fx.otherMember, ServiceRecordStatus.CONFIRMED, "2人目");
        persist(fx.supporter, ServiceRecordStatus.CONFIRMED, "3人目");
        persist(fx.teamBAdmin, ServiceRecordStatus.CONFIRMED, "4人目");
        int four = userSelects();
        assertThat(string(call(fx.admin, get(RECORDS, fx.teamA), 200), "$.data[0].memberName")).isNotBlank();
        assertThat(four).as("人数に比例しない").isEqualTo(one);
    }

    private int userSelects() throws Exception {
        em.flush();
        em.clear();
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            call(fx.admin, get(RECORDS, fx.teamA), 200);
            return (int) capture.capturedSqls().stream()
                    .filter(sql -> sql.toLowerCase().contains("from users ")).count();
        }
    }

    // ── カスタム項目の並び ────────────────────────────────────────────────

    @Test
    @DisplayName("customFields: 項目・値の登録順によらず、項目の sortOrder、同じなら項目 ID の順に並ぶ")
    void customFields_orderedByFieldSortOrder() throws Exception {
        enableDashboard(true);
        Long id = persist(fx.member, ServiceRecordStatus.CONFIRMED, "並び");
        Long last = customField("最後", 3);
        Long first = customField("最初", 1);
        Long tieLower = customField("同順の先", 2);
        Long tieHigher = customField("同順の後", 2);
        for (Long fieldId : List.of(tieHigher, last, tieLower, first)) {
            em.persist(ServiceRecordValueEntity.builder().serviceRecordId(id).fieldId(fieldId).value("値").build());
        }
        em.flush();
        em.clear();

        assertFieldOrder("詳細", call(fx.admin, get(RECORDS + "/{id}", fx.teamA, id), 200), "$.data");
        assertFieldOrder("一覧", call(fx.admin, get(RECORDS, fx.teamA), 200), "$.data[0]");
        assertFieldOrder("メンバー履歴", call(fx.admin, get(HISTORY, fx.teamA, fx.member), 200), "$.data[0]");
        assertFieldOrder("本人向け", call(fx.member, get("/api/v1/service-records/me"), 200), "$.data[0]");
    }

    private void assertFieldOrder(String name, MvcResult result, String record) throws Exception {
        assertThat(JsonPath.<List<String>>read(text(result), record + ".customFields[*].fieldName")).as(name)
                .containsExactly("最初", "同順の先", "同順の後", "最後");
    }

    private Long customField(String name, int sortOrder) {
        ServiceRecordFieldEntity field = ServiceRecordFieldEntity.builder()
                .teamId(fx.teamA).fieldName(name).fieldType(FieldType.TEXT).sortOrder(sortOrder).build();
        em.persist(field);
        return field.getId();
    }

    // ── 対象者の検証 ──────────────────────────────────────────────────────

    @Test
    @DisplayName("作成: SUPPORTER・他チーム・脱退済み・存在しない利用者は 422 SERVICE_RECORD_024 で、行が増えない")
    void create_ineligibleMember_is422() throws Exception {
        Long left = leftMember();
        for (Long target : List.of(fx.supporter, fx.teamBAdmin, left, MISSING_USER_ID)) {
            long before = recordRepository.count();
            assertIneligible(call(fx.admin, json(post(RECORDS, fx.teamA), body(target, null)), 422));
            assertThat(recordRepository.count()).isEqualTo(before);
        }
    }

    @Test
    @DisplayName("作成: 権限の無い人は、対象者が不適格でも 403（検証より権限が先）")
    void create_forbiddenBeforeValidation() throws Exception {
        for (Long actor : List.of(fx.member, fx.supporter, fx.teamBAdmin, fx.systemAdmin, fx.systemAdminMember)) {
            for (Long target : List.of(fx.member, MISSING_USER_ID)) {
                assertThat(string(call(actor, json(post(RECORDS, fx.teamA), body(target, null)), 403), "$.error.code"))
                        .isEqualTo("COMMON_002");
            }
        }
    }

    @Test
    @DisplayName("一括作成: BEST_EFFORT は不適格の行だけ FAILED、ALL_OR_NOTHING は全体が 422 で 1 行も残らない")
    void bulk_ineligibleMember() throws Exception {
        long before = recordRepository.count();
        MvcResult best = call(fx.admin, json(post(RECORDS + "/bulk", fx.teamA), bulk("BEST_EFFORT")), 207);
        assertThat((List<String>) JsonPath.read(text(best), "$.data.results[*].status"))
                .containsExactly("SUCCESS", "FAILED", "SUCCESS");
        assertThat(string(best, "$.data.results[1].error")).isNotBlank();
        assertThat(recordRepository.count()).isEqualTo(before + 2);

        assertIneligible(call(fx.admin, json(post(RECORDS + "/bulk", fx.teamA), bulk("ALL_OR_NOTHING")), 422));
        assertThat(recordRepository.count()).isEqualTo(before + 2);
    }

    @Test
    @DisplayName("更新: 対象者を不適格な人へ変えると 422 で行は変わらず、変えなければ脱退済みの人の記録も直せる")
    void update_validatesOnlyWhenChanged() throws Exception {
        Long left = leftMember();
        Long id = persist(left, ServiceRecordStatus.CONFIRMED, "元の記録");
        assertIneligible(call(fx.admin, json(put(RECORDS + "/{id}", fx.teamA, id), body(fx.supporter, null)), 422));
        em.clear();
        assertThat(recordRepository.findById(id).orElseThrow().getTitle()).isEqualTo("元の記録");

        MvcResult updated = call(fx.admin, json(put(RECORDS + "/{id}", fx.teamA, id), body(left, null)), 200);
        assertThat(string(updated, "$.data.title")).isEqualTo("施術");
        assertThat(longAt(updated, "$.data.memberUserId")).isEqualTo(left);
    }

    // ── メンバー閲覧制限 ───────────────────────────────────────────────────

    @Test
    @DisplayName("一覧: 管理者は全件、管理者以外は共有が有効なら本人の確定済みだけ・無効なら 0 件（total も絞り込み後）")
    void list_visibility() throws Exception {
        Stage s = stage();
        assertList(fx.admin, get(RECORDS, fx.teamA), s.mine, s.myDraft, s.others);
        assertList(fx.member, get(RECORDS, fx.teamA), s.mine);
        assertList(fx.member, get(RECORDS, fx.teamA).param("memberUserId", fx.otherMember.toString()));
        assertList(fx.member, get(RECORDS, fx.teamA).param("status", "DRAFT"));
        assertList(fx.supporter, get(RECORDS, fx.teamA));
        assertList(fx.systemAdminMember, get(RECORDS, fx.teamA));

        enableDashboard(false);
        assertList(fx.member, get(RECORDS, fx.teamA));
        assertList(fx.admin, get(RECORDS, fx.teamA), s.mine, s.myDraft, s.others);

        settingsRepository.deleteAll(settingsRepository.findByTeamId(fx.teamA).stream().toList());
        em.flush();
        assertList(fx.member, get(RECORDS, fx.teamA));
    }

    @Test
    @DisplayName("詳細: 見えない記録（他人・自分の下書き・共有が無効）は、存在しない記録と同じ 404 の応答になる")
    void detail_visibility() throws Exception {
        Stage s = stage();
        String missing = errorOf(call(fx.member, get(RECORDS + "/{id}", fx.teamA, 987_654_321L), 404));
        assertThat(missing).contains("SERVICE_RECORD_001");

        call(fx.member, get(RECORDS + "/{id}", fx.teamA, s.mine), 200);
        for (Long id : List.of(s.myDraft, s.others)) {
            call(fx.admin, get(RECORDS + "/{id}", fx.teamA, id), 200);
            for (Long actor : List.of(fx.member, fx.supporter, fx.systemAdminMember)) {
                assertThat(errorOf(call(actor, get(RECORDS + "/{id}", fx.teamA, id), 404))).isEqualTo(missing);
            }
        }
        enableDashboard(false);
        assertThat(errorOf(call(fx.member, get(RECORDS + "/{id}", fx.teamA, s.mine), 404))).isEqualTo(missing);
        call(fx.admin, get(RECORDS + "/{id}", fx.teamA, s.mine), 200);
    }

    @Test
    @DisplayName("メンバー履歴: 管理者は対象者の全件、管理者以外は本人の確定済みだけ・他人は 0 件")
    void history_visibility() throws Exception {
        Stage s = stage();
        assertList(fx.admin, get(HISTORY, fx.teamA, fx.member), s.mine, s.myDraft);
        assertList(fx.member, get(HISTORY, fx.teamA, fx.member), s.mine);
        assertList(fx.member, get(HISTORY, fx.teamA, fx.otherMember));
        assertList(fx.systemAdminMember, get(HISTORY, fx.teamA, fx.member));
        enableDashboard(false);
        assertList(fx.member, get(HISTORY, fx.teamA, fx.member));
    }

    @Test
    @DisplayName("メンバー履歴サマリー: 他人・共有が無効なら空の集計（0 件・最終日なし・担当者なし）")
    void summary_visibility() throws Exception {
        stage();
        String summary = HISTORY + "/summary";
        assertThat(longAt(call(fx.admin, get(summary, fx.teamA, fx.otherMember), 200), "$.data.totalCount")).isEqualTo(1);
        assertThat(longAt(call(fx.member, get(summary, fx.teamA, fx.member), 200), "$.data.totalCount")).isEqualTo(1);
        assertEmptySummary(call(fx.member, get(summary, fx.teamA, fx.otherMember), 200));
        assertEmptySummary(call(fx.systemAdminMember, get(summary, fx.teamA, fx.member), 200));
        enableDashboard(false);
        assertEmptySummary(call(fx.member, get(summary, fx.teamA, fx.member), 200));
    }

    @Test
    @DisplayName("CSV: 管理者は確定済みの全件、管理者以外は本人の確定済みだけ・共有が無効なら見出しだけ")
    void export_visibility() throws Exception {
        stage();
        assertThat(text(call(fx.admin, get(RECORDS + "/export", fx.teamA), 200))).contains("本人の確定", "他人の確定");
        assertThat(text(call(fx.member, get(RECORDS + "/export", fx.teamA), 200)))
                .contains("本人の確定").doesNotContain("他人の確定", "本人の下書き");
        assertThat(text(call(fx.member,
                get(RECORDS + "/export", fx.teamA).param("memberUserId", fx.otherMember.toString()), 200)))
                .contains("サービス日").doesNotContain("他人の確定");
        assertThat(text(call(fx.systemAdminMember, get(RECORDS + "/export", fx.teamA), 200)))
                .doesNotContain("本人の確定", "他人の確定");
        enableDashboard(false);
        assertThat(text(call(fx.member, get(RECORDS + "/export", fx.teamA), 200)))
                .contains("サービス日").doesNotContain("本人の確定");
    }

    @Test
    @DisplayName("門: 他チームの ADMIN・無所属の SYSTEM_ADMIN は、読み取りの全経路で 403 COMMON_002")
    void outsiders_areForbidden() throws Exception {
        Stage s = stage();
        for (Long actor : List.of(fx.teamBAdmin, fx.systemAdmin)) {
            for (MockHttpServletRequestBuilder request : List.of(get(RECORDS, fx.teamA),
                    get(RECORDS + "/{id}", fx.teamA, s.mine), get(HISTORY, fx.teamA, fx.member),
                    get(HISTORY + "/summary", fx.teamA, fx.member), get(RECORDS + "/export", fx.teamA))) {
                assertThat(string(call(actor, request, 403), "$.error.code")).isEqualTo("COMMON_002");
            }
        }
    }

    // ── 補助 ────────────────────────────────────────────────────────────

    private record Stage(Long mine, Long myDraft, Long others) {}

    private Stage stage() {
        enableDashboard(true);
        return new Stage(persist(fx.member, ServiceRecordStatus.CONFIRMED, "本人の確定"),
                persist(fx.member, ServiceRecordStatus.DRAFT, "本人の下書き"),
                persist(fx.otherMember, ServiceRecordStatus.CONFIRMED, "他人の確定"));
    }

    private void enableDashboard(boolean enabled) {
        ServiceRecordSettingsEntity settings = settingsRepository.findByTeamId(fx.teamA)
                .orElseGet(() -> ServiceRecordSettingsEntity.builder().teamId(fx.teamA).build());
        settings.update(enabled, false);
        settingsRepository.saveAndFlush(settings);
        em.clear();
    }

    private Long persist(Long memberUserId, ServiceRecordStatus status, String title) {
        Long id = recordRepository.saveAndFlush(ServiceRecordEntity.builder()
                .teamId(fx.teamA).memberUserId(memberUserId).staffUserId(fx.admin)
                .serviceDate(LocalDate.now()).title(title).durationMinutes(30).status(status).build()).getId();
        em.clear();
        return id;
    }

    private Long leftMember() {
        Long left = fx.insertUser("退会", "者");
        fx.join(left, fx.teamA, com.mannschaft.app.membership.domain.RoleKind.MEMBER);
        fx.leave(left, fx.teamA);
        return left;
    }

    private Map<String, Object> body(Long memberUserId, String status) {
        Map<String, Object> body = new HashMap<>();
        body.put("memberUserId", memberUserId);
        body.put("serviceDate", LocalDate.now().toString());
        body.put("title", "施術");
        body.put("note", "経過良好");
        if (status != null) {
            body.put("status", status);
        }
        return body;
    }

    private Map<String, Object> bulk(String mode) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("mode", mode);
        request.put("records", List.of(body(fx.member, null), body(fx.supporter, null), body(fx.otherMember, null)));
        return request;
    }

    private MvcResult call(Long actor, MockHttpServletRequestBuilder request, int expectedStatus) throws Exception {
        MvcResult result = mockMvc.perform(request.with(user(actor.toString()))).andReturn();
        assertThat(result.getResponse().getStatus()).as(text(result)).isEqualTo(expectedStatus);
        return result;
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Object body) throws Exception {
        return request.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
    }

    private void assertList(Long actor, MockHttpServletRequestBuilder request, Long... expectedIds) throws Exception {
        String text = text(call(actor, request, 200));
        List<Number> ids = JsonPath.read(text, "$.data[*].id");
        assertThat(ids.stream().map(Number::longValue)).as("actor=%s", actor).containsExactlyInAnyOrder(expectedIds);
        assertThat(((Number) JsonPath.read(text, "$.meta.total")).intValue()).as("total").isEqualTo(expectedIds.length);
    }

    private void assertIneligible(MvcResult result) throws Exception {
        assertThat(string(result, "$.error.code")).isEqualTo(MEMBER_NOT_ELIGIBLE);
    }

    private void assertEmptySummary(MvcResult result) throws Exception {
        assertThat(longAt(result, "$.data.totalCount")).isZero();
        assertThat(longAt(result, "$.data.totalDurationMinutes")).isZero();
        assertThat((Object) JsonPath.read(text(result), "$.data.lastServiceDate")).isNull();
        assertThat((List<?>) JsonPath.read(text(result), "$.data.topStaff")).isEmpty();
    }

    private static String errorOf(MvcResult result) throws Exception {
        return JsonPath.read(text(result), "$.error").toString();
    }

    private static String text(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static String string(MvcResult result, String path) throws Exception {
        return JsonPath.read(text(result), path);
    }

    private static Long longAt(MvcResult result, String path) throws Exception {
        return ((Number) JsonPath.read(text(result), path)).longValue();
    }
}
