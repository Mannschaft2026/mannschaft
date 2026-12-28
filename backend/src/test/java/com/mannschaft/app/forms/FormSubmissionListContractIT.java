package com.mannschaft.app.forms;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.forms.dto.CreateFormSubmissionRequest;
import com.mannschaft.app.forms.service.FormSubmissionService;
import com.mannschaft.app.support.test.BoundSqlCapture;
import com.mannschaft.app.support.test.MembershipTestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * フォームの一覧の契約テスト（CMP-261226-0551 契約書 B11〜B13・試練）。
 *
 * <p>DisplayName の「回帰ガード」は実装前から green で、変更後も守る動き。それ以外は規則が未実装のため
 * 実装前は red になる。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("フォーム提出一覧 契約テスト（B11〜B13）")
class FormSubmissionListContractIT extends FormContractITSupport {

    private static final Long ADMIN = 926122701L;
    private static final Long MEMBER = 926122702L;
    private static final Long COLLEAGUE = 926122703L;
    private static final Long OUTSIDER = 926122704L;
    private static final LocalDateTime BASE = LocalDateTime.of(2026, 5, 1, 10, 0);

    @Autowired private FormSubmissionService submissionService;

    @BeforeEach
    void setUp() {
        openFeatureInTestTransaction();
        for (Long id : List.of(ADMIN, MEMBER, COLLEAGUE, OUTSIDER)) {
            MembershipTestHelper.insertActiveUser(em, id);
        }
    }

    private Long newScope(Scope scope) {
        Long scopeId = insertScope(scope, "フォーム一覧");
        joinAsAdmin(scope, scopeId, ADMIN);
        join(scope, scopeId, MEMBER);
        join(scope, scopeId, COLLEAGUE);
        return scopeId;
    }

    private static MockHttpServletRequestBuilder my(Scope scope, Long scopeId) {
        return get("/api/v1/{type}/{id}/form-submissions/my", scope.path, scopeId);
    }

    // ═════════════ B11: 絞り込み ═════════════

    /** 絞り込みの検査用データ。対象の2テンプレートに本人の全状態1件ずつと、混ざってはならない行を入れる。 */
    private final class Mixed {
        final Long scopeId;
        final Long templateA;
        final Long templateB;
        final Map<SubmissionStatus, Long> a = new EnumMap<>(SubmissionStatus.class);
        final Map<SubmissionStatus, Long> b = new EnumMap<>(SubmissionStatus.class);

        Mixed(Scope scope) {
            scopeId = newScope(scope);
            templateA = saveTemplate(scope, scopeId, "用紙A", FormStatus.PUBLISHED);
            templateB = saveTemplate(scope, scopeId, "用紙B", FormStatus.PUBLISHED);
            Long otherScopeId = newScope(scope);
            for (SubmissionStatus s : SubmissionStatus.values()) {
                a.put(s, saveSubmission(scope, scopeId, templateA, MEMBER, s));
                b.put(s, saveSubmission(scope, scopeId, templateB, MEMBER, s));
                // 他人の提出
                saveSubmission(scope, scopeId, templateA, COLLEAGUE, s);
                // 本人の、同じ種別の別スコープの提出（templateId は同じ値にして絞り込みだけでは除けないようにする）
                saveSubmission(scope, otherScopeId, templateA, MEMBER, s);
                // 本人の、ID が同じで種別が違うスコープの提出
                saveSubmission(scope.other(), scopeId, templateA, MEMBER, s);
                // 削除済みの提出
                softDelete("form_submissions", saveSubmission(scope, scopeId, templateA, MEMBER, s));
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B11: templateId だけで絞ると、そのテンプレートの本人・当該スコープの提出だけになり総件数も一致する")
    void templateIdだけで絞る(Scope scope) throws Exception {
        Mixed m = new Mixed(scope);

        Reply reply = sendOk(MEMBER, my(scope, m.scopeId).param("templateId", m.templateA.toString()));

        assertThat(reply.ids()).containsExactlyInAnyOrderElementsOf(m.a.values());
        assertThat(reply.total()).isEqualTo(5);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B11: status 1つで絞ると、その状態の本人・当該スコープの提出だけになり総件数も一致する")
    void statusひとつで絞る(Scope scope) throws Exception {
        Mixed m = new Mixed(scope);

        for (SubmissionStatus s : SubmissionStatus.values()) {
            Reply reply = sendOk(MEMBER, my(scope, m.scopeId).param("status", s.name()));

            assertThat(reply.ids()).as(s.name()).containsExactlyInAnyOrder(m.a.get(s), m.b.get(s));
            assertThat(reply.total()).as(s.name()).isEqualTo(2);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B11: status を複数渡すと、いずれかの状態の提出になる")
    void statusを複数渡す(Scope scope) throws Exception {
        Mixed m = new Mixed(scope);

        Reply reply = sendOk(MEMBER, my(scope, m.scopeId).param("status", "DRAFT", "RETURNED"));

        assertThat(reply.ids()).containsExactlyInAnyOrder(
                m.a.get(SubmissionStatus.DRAFT), m.b.get(SubmissionStatus.DRAFT),
                m.a.get(SubmissionStatus.RETURNED), m.b.get(SubmissionStatus.RETURNED));
        assertThat(reply.total()).isEqualTo(4);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B11: templateId と status を併用すると両方を満たす提出だけになる")
    void templateIdとstatusを併用する(Scope scope) throws Exception {
        Mixed m = new Mixed(scope);

        Reply reply = sendOk(MEMBER, my(scope, m.scopeId)
                .param("templateId", m.templateA.toString()).param("status", "DRAFT", "RETURNED"));

        assertThat(reply.ids()).containsExactlyInAnyOrder(
                m.a.get(SubmissionStatus.DRAFT), m.a.get(SubmissionStatus.RETURNED));
        assertThat(reply.total()).isEqualTo(2);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B11: 自分の提出が無いテンプレートで絞ると、他人の提出があっても0件")
    void 自分の提出が無いテンプレートは0件(Scope scope) throws Exception {
        Mixed m = new Mixed(scope);
        Long colleagueOnly = saveTemplate(scope, m.scopeId, "同僚だけ", FormStatus.PUBLISHED);
        saveSubmission(scope, m.scopeId, colleagueOnly, COLLEAGUE, SubmissionStatus.DRAFT);

        Reply reply = sendOk(MEMBER, my(scope, m.scopeId).param("templateId", colleagueOnly.toString()));

        assertThat(reply.ids()).isEmpty();
        assertThat(reply.total()).isZero();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B11 回帰ガード: 絞り込み未指定なら本人・当該スコープの全提出（他人・他スコープ・削除済みは混ざらない）")
    void 未指定なら全件(Scope scope) throws Exception {
        Mixed m = new Mixed(scope);

        Reply reply = sendOk(MEMBER, my(scope, m.scopeId));

        List<Long> expected = new ArrayList<>(m.a.values());
        expected.addAll(m.b.values());
        assertThat(reply.ids()).containsExactlyInAnyOrderElementsOf(expected);
        assertThat(reply.total()).isEqualTo(10);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B11: 20件を超えても絞り込みはページ分けの前に効き、総件数・総ページ数が絞り込み後の値になる（AC-26）")
    void 二十件超でも総件数が正しい(Scope scope) throws Exception {
        Long scopeId = newScope(scope);
        Long target = saveTemplate(scope, scopeId, "対象", FormStatus.PUBLISHED);
        Long noise = saveTemplate(scope, scopeId, "対象外", FormStatus.PUBLISHED);
        List<Long> drafts = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            Long id = saveSubmission(scope, scopeId, target, MEMBER, SubmissionStatus.DRAFT);
            setTimes(id, BASE, BASE.plusMinutes(i));
            drafts.add(id);
        }
        // 対象より新しい対象外の行で1ページ目を埋める
        for (int i = 0; i < 22; i++) {
            setTimes(saveSubmission(scope, scopeId, target, MEMBER, SubmissionStatus.SUBMITTED),
                    BASE.plusDays(1), BASE.plusDays(1));
            setTimes(saveSubmission(scope, scopeId, noise, MEMBER, SubmissionStatus.DRAFT),
                    BASE.plusDays(1), BASE.plusDays(1));
        }
        Collections.reverse(drafts);

        Reply first = sendOk(MEMBER, my(scope, scopeId)
                .param("templateId", target.toString()).param("status", "DRAFT"));
        Reply second = sendOk(MEMBER, my(scope, scopeId)
                .param("templateId", target.toString()).param("status", "DRAFT").param("page", "1"));

        assertThat(first.ids()).isEqualTo(drafts.subList(0, 20));
        assertThat(second.ids()).isEqualTo(drafts.subList(20, 25));
        for (Reply reply : List.of(first, second)) {
            assertThat(reply.total()).isEqualTo(25);
            assertThat(reply.body().at("/meta/totalPages").asInt()).isEqualTo(2);
            assertThat(reply.body().at("/meta/size").asInt()).isEqualTo(20);
        }
    }

    static Stream<Arguments> 不正なstatus() {
        return Stream.of(Scope.values()).flatMap(scope -> Stream.of(
                Arguments.of(scope, List.of("BOGUS")),
                Arguments.of(scope, List.of("DRAFT", "BOGUS"))));
    }

    @ParameterizedTest(name = "{0} status={1}")
    @MethodSource("不正なstatus")
    @DisplayName("B11: 列挙に無い status は、正しい値と一緒でも 400 COMMON_001")
    void 不正なstatusは400(Scope scope, List<String> statuses) throws Exception {
        Long scopeId = newScope(scope);

        Reply reply = send(MEMBER, my(scope, scopeId).param("status", statuses.toArray(String[]::new)));

        assertRejected(reply, 400, "COMMON_001");
        assertThat(reply.errorFields()).containsExactly("status");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B11 回帰ガード: 絞り込みを付けても非メンバーは 403・未認証は 401")
    void 絞り込みを付けても認可は変わらない(Scope scope) throws Exception {
        Mixed m = new Mixed(scope);

        Reply outsider = send(OUTSIDER, my(scope, m.scopeId)
                .param("templateId", m.templateA.toString()).param("status", "DRAFT"));
        Reply anonymous = send(null, my(scope, m.scopeId)
                .param("templateId", m.templateA.toString()).param("status", "DRAFT"));

        assertRejected(outsider, 403, "COMMON_002");
        // 権限の無い人には、不正な status でも 403 が先
        assertRejected(send(OUTSIDER, my(scope, m.scopeId).param("status", "BOGUS")), 403, "COMMON_002");
        assertThat(anonymous.status()).isEqualTo(401);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B11(D3): テンプレート別の提出一覧の不正な status は 500 でなく 400 COMMON_001")
    void 管理者の一覧の不正な状態は400(Scope scope) throws Exception {
        Long scopeId = newScope(scope);
        Long template = saveTemplate(scope, scopeId, "用紙", FormStatus.PUBLISHED);

        Reply reply = send(ADMIN, SubmissionList.管理者の一覧.request(scope, scopeId, template)
                .param("status", "BOGUS"));

        assertRejected(reply, 400, "COMMON_001");
    }

    // ═════════════ B11: 並び順 ═════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B11: status 指定時は updatedAt 降順（作成順・id 順とは独立）。size=1 で最後に更新した続きが取れる")
    void status指定時は更新の新しい順(Scope scope) throws Exception {
        Long scopeId = newScope(scope);
        Long template = saveTemplate(scope, scopeId, "続き", FormStatus.PUBLISHED);
        Long middle = saveSubmission(scope, scopeId, template, MEMBER, SubmissionStatus.DRAFT);
        Long latest = saveSubmission(scope, scopeId, template, MEMBER, SubmissionStatus.RETURNED);
        Long oldest = saveSubmission(scope, scopeId, template, MEMBER, SubmissionStatus.DRAFT);
        Long submitted = saveSubmission(scope, scopeId, template, MEMBER, SubmissionStatus.SUBMITTED);
        setTimes(middle, BASE.plusHours(1), BASE.plusDays(2));
        setTimes(latest, BASE, BASE.plusDays(3));
        setTimes(oldest, BASE.plusHours(2), BASE.plusDays(1));
        setTimes(submitted, BASE.plusHours(3), BASE.plusDays(9));

        Reply all = sendOk(MEMBER, my(scope, scopeId).param("status", "DRAFT", "RETURNED"));
        Reply one = sendOk(MEMBER, my(scope, scopeId).param("templateId", template.toString())
                .param("status", "DRAFT", "RETURNED").param("size", "1"));

        assertThat(all.ids()).containsExactly(latest, middle, oldest);
        assertThat(one.ids()).containsExactly(latest);
        assertThat(one.total()).isEqualTo(3);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B11: status 指定時に updatedAt が同じ行は id 降順で並び、ページをまたいでも重複・欠落しない")
    void 更新日時が同じならidの降順(Scope scope) throws Exception {
        Long scopeId = newScope(scope);
        Long template = saveTemplate(scope, scopeId, "同時刻", FormStatus.PUBLISHED);
        List<Long> expected = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            Long id = saveSubmission(scope, scopeId, template, MEMBER, SubmissionStatus.DRAFT);
            setTimes(id, BASE.minusMinutes(i), BASE);
            expected.add(id);
        }
        // 絞り込みが効いていることも同時に確かめる
        saveSubmission(scope, scopeId, template, MEMBER, SubmissionStatus.APPROVED);
        Collections.reverse(expected);

        List<Long> actual = new ArrayList<>();
        for (int page = 0; page < 3; page++) {
            actual.addAll(sendOk(MEMBER, my(scope, scopeId).param("status", "DRAFT")
                    .param("size", "3").param("page", String.valueOf(page))).ids());
        }

        assertThat(actual).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B11 回帰ガード: 絞り込み未指定の並びは createdAt 降順（updatedAt では並べない）")
    void 未指定は作成の新しい順(Scope scope) throws Exception {
        Long scopeId = newScope(scope);
        List<Long> expected = saveInCreatedOrder(scope, scopeId,
                saveTemplate(scope, scopeId, "作成順", FormStatus.PUBLISHED));

        assertThat(sendOk(MEMBER, my(scope, scopeId)).ids()).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B11: templateId だけを指定したときの並びは createdAt 降順（updatedAt では並べない）")
    void templateIdだけなら作成の新しい順(Scope scope) throws Exception {
        Long scopeId = newScope(scope);
        Long target = saveTemplate(scope, scopeId, "作成順", FormStatus.PUBLISHED);
        List<Long> expected = saveInCreatedOrder(scope, scopeId, target);
        Long other = saveTemplate(scope, scopeId, "別", FormStatus.PUBLISHED);
        saveSubmission(scope, scopeId, other, MEMBER, SubmissionStatus.DRAFT);

        assertThat(sendOk(MEMBER, my(scope, scopeId).param("templateId", target.toString())).ids())
                .isEqualTo(expected);
    }

    /** createdAt と updatedAt・id の順が食い違う3件を作り、createdAt 降順の ID を返す。 */
    private List<Long> saveInCreatedOrder(Scope scope, Long scopeId, Long template) {
        Long newest = saveSubmission(scope, scopeId, template, MEMBER, SubmissionStatus.DRAFT);
        Long oldest = saveSubmission(scope, scopeId, template, MEMBER, SubmissionStatus.SUBMITTED);
        Long middle = saveSubmission(scope, scopeId, template, MEMBER, SubmissionStatus.RETURNED);
        setTimes(newest, BASE.plusDays(3), BASE.plusDays(4));
        setTimes(oldest, BASE.plusDays(1), BASE.plusDays(6));
        setTimes(middle, BASE.plusDays(2), BASE.plusDays(5));
        return List.of(newest, middle, oldest);
    }

    // ═════════════ B12: templateName ═════════════

    /** 提出1件を返す操作。 */
    enum SingleOperation {
        作成_下書き, 作成_即時提出, 詳細取得, 更新, 提出, 承認, 却下, 差戻し
    }

    static Stream<Arguments> 単体の操作() {
        return Stream.of(Scope.values()).flatMap(scope ->
                Stream.of(SingleOperation.values()).map(op -> Arguments.of(scope, op)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("単体の操作")
    @DisplayName("B12: 提出1件を返す全ての操作の応答で meta.templateName にフォーム名が入る")
    void 単体の応答にフォーム名が入る(Scope scope, SingleOperation op) throws Exception {
        Long scopeId = newScope(scope);
        Long template = saveTemplate(scope, scopeId, "休暇届", FormStatus.PUBLISHED, b -> b.requiresApproval(true));
        saveField(template, "reason", FormFieldType.TEXT, null, 0);
        SubmissionStatus before = switch (op) {
            case 承認, 却下, 差戻し -> SubmissionStatus.SUBMITTED;
            default -> SubmissionStatus.DRAFT;
        };
        Long submission = saveSubmission(scope, scopeId, template, MEMBER, before);
        String mine = "/api/v1/" + scope.path + "/" + scopeId + "/form-submissions";
        String managed = "/api/v1/" + scope.path + "/" + scopeId + "/form-templates/" + template
                + "/submissions/" + submission;
        List<Map<String, Object>> values =
                List.of(Map.of("fieldKey", "reason", "fieldType", "TEXT", "textValue", "私用"));

        Reply reply = switch (op) {
            case 作成_下書き -> send(MEMBER, json(post(mine), Map.of("templateId", template, "values", values)));
            case 作成_即時提出 -> send(MEMBER, json(post(mine),
                    Map.of("templateId", template, "values", values, "submitImmediately", true)));
            case 詳細取得 -> send(MEMBER, get(mine + "/" + submission));
            case 更新 -> send(MEMBER, json(put(mine + "/" + submission), Map.of("values", values)));
            case 提出 -> send(MEMBER, post(mine + "/" + submission + "/submit"));
            case 承認 -> send(ADMIN, post(managed + "/approve"));
            case 却下 -> send(ADMIN, post(managed + "/reject"));
            case 差戻し -> send(ADMIN, post(managed + "/return"));
        };

        assertThat(reply.status()).as("前提: 操作は成功する（応答 %s）", reply.body())
                .isEqualTo(op.name().startsWith("作成") ? 201 : 200);
        assertThat(reply.body().at("/data/meta/templateId").asLong()).isEqualTo(template);
        assertThat(reply.body().at("/data/meta/templateName").asText())
                .as("meta.templateName（応答 %s）", reply.body()).isEqualTo("休暇届");
    }

    @Test
    @DisplayName("B12: 大会提出枠の経路の応答でも meta.templateName にフォーム名が入る")
    void 大会経路の応答にフォーム名が入る() {
        Long teamId = newScope(Scope.TEAM);
        Long template = saveTemplate(Scope.TEAM, teamId, "メンバー表", FormStatus.PUBLISHED);
        em.clear();

        JsonNode response = objectMapper.valueToTree(submissionService.createSubmissionForRequirement(
                "TEAM", teamId, MEMBER, UUID.randomUUID(),
                objectMapper.convertValue(Map.of("templateId", template), CreateFormSubmissionRequest.class)));

        assertThat(response.at("/meta/templateId").asLong()).isEqualTo(template);
        assertThat(response.at("/meta/templateName").asText()).as("応答 %s", response).isEqualTo("メンバー表");
    }

    /** 提出の一覧。 */
    enum SubmissionList {
        自分の一覧, 自分の一覧_絞り込み, 管理者の一覧, 管理者の一覧_状態指定, 横断一覧;

        MockHttpServletRequestBuilder request(Scope scope, Long scopeId, Long templateId) {
            return switch (this) {
                case 自分の一覧 -> my(scope, scopeId);
                case 自分の一覧_絞り込み -> my(scope, scopeId).param("status", "DRAFT", "RETURNED");
                case 管理者の一覧 -> get("/api/v1/{type}/{id}/form-templates/{template}/submissions",
                        scope.path, scopeId, templateId);
                case 管理者の一覧_状態指定 -> get("/api/v1/{type}/{id}/form-templates/{template}/submissions",
                        scope.path, scopeId, templateId).param("status", "DRAFT");
                case 横断一覧 -> get("/api/v1/me/form-submissions");
            };
        }

        boolean managed() {
            return this == 管理者の一覧 || this == 管理者の一覧_状態指定;
        }

        Long viewer() {
            return managed() ? ADMIN : MEMBER;
        }
    }

    static Stream<Arguments> 提出の一覧() {
        return Stream.of(Scope.values()).flatMap(scope ->
                Stream.of(SubmissionList.values()).map(list -> Arguments.of(scope, list)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("提出の一覧")
    @DisplayName("B12: 提出の一覧の各行に、その行のテンプレートの名前が入る")
    void 一覧の各行にフォーム名が入る(Scope scope, SubmissionList list) throws Exception {
        Long scopeId = newScope(scope);
        Long templateA = saveTemplate(scope, scopeId, "用紙A", FormStatus.PUBLISHED);
        Long templateB = saveTemplate(scope, scopeId, "用紙B", FormStatus.CLOSED);
        saveSubmission(scope, scopeId, templateA, MEMBER, SubmissionStatus.DRAFT);
        saveSubmission(scope, scopeId, templateB, MEMBER, SubmissionStatus.DRAFT);
        saveSubmission(scope, scopeId, templateA, MEMBER, SubmissionStatus.DRAFT);

        JsonNode data = sendOk(list.viewer(), list.request(scope, scopeId, templateA)).body().at("/data");

        assertThat(data).hasSize(list.managed() ? 2 : 3);
        for (JsonNode row : data) {
            String expected = row.at("/meta/templateId").asLong() == templateA ? "用紙A" : "用紙B";
            assertThat(row.at("/meta/templateName").asText()).as("行 %s", row).isEqualTo(expected);
        }
    }

    /** テンプレート別の一覧は削除済みテンプレートを 404 にするため除く（下の回帰ガードで固定）。 */
    static Stream<Arguments> 本人の一覧() {
        return 提出の一覧().filter(args -> !((SubmissionList) args.get()[1]).managed());
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("本人の一覧")
    @DisplayName("B12: 論理削除されたテンプレートの提出は、行を残したまま templateName が null（項目自体は出す。AC-29）")
    void 削除済みテンプレートの行は名前だけnull(Scope scope, SubmissionList list) throws Exception {
        Long scopeId = newScope(scope);
        Long alive = saveTemplate(scope, scopeId, "現役", FormStatus.PUBLISHED);
        Long deleted = saveTemplate(scope, scopeId, "廃止", FormStatus.PUBLISHED);
        Long aliveRow = saveSubmission(scope, scopeId, alive, MEMBER, SubmissionStatus.DRAFT);
        Long deletedRow = saveSubmission(scope, scopeId, deleted, MEMBER, SubmissionStatus.DRAFT);
        softDelete("form_templates", deleted);

        Reply reply = sendOk(list.viewer(), list.request(scope, scopeId, alive));

        assertThat(reply.ids()).containsExactlyInAnyOrder(aliveRow, deletedRow);
        assertThat(reply.total()).isEqualTo(2);
        for (JsonNode row : reply.body().at("/data")) {
            assertThat(row.at("/meta").has("templateName")).as("templateName の有無 %s", row).isTrue();
            if (row.get("id").asLong() == deletedRow) {
                assertThat(row.at("/meta/templateName").isNull()).as("行 %s", row).isTrue();
            } else {
                assertThat(row.at("/meta/templateName").asText()).isEqualTo("現役");
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B12: 論理削除されたテンプレートの提出の詳細は 200 のまま templateName が null")
    void 削除済みテンプレートの詳細は名前だけnull(Scope scope) throws Exception {
        Long scopeId = newScope(scope);
        Long deleted = saveTemplate(scope, scopeId, "廃止", FormStatus.PUBLISHED);
        Long submission = saveSubmission(scope, scopeId, deleted, MEMBER, SubmissionStatus.SUBMITTED);
        softDelete("form_templates", deleted);

        JsonNode meta = sendOk(MEMBER, get("/api/v1/{type}/{id}/form-submissions/{sid}",
                scope.path, scopeId, submission)).body().at("/data/meta");

        assertThat(meta.at("/templateId").asLong()).isEqualTo(deleted);
        assertThat(meta.has("templateName")).as("templateName の有無 %s", meta).isTrue();
        assertThat(meta.get("templateName").isNull()).as("meta %s", meta).isTrue();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B12 回帰ガード: 論理削除されたテンプレートのテンプレート別一覧は 404 FORM_001")
    void 削除済みテンプレートの管理一覧は404(Scope scope) throws Exception {
        Long scopeId = newScope(scope);
        Long deleted = saveTemplate(scope, scopeId, "廃止", FormStatus.PUBLISHED);
        softDelete("form_templates", deleted);

        assertRejected(send(ADMIN, SubmissionList.管理者の一覧.request(scope, scopeId, deleted)), 404, "FORM_001");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B12 回帰ガード: 提出者番号・提出回数・作成日・更新日は meta と audit に入り、提出者が null の行も落ちない（AC-11・AC-29）")
    void 一覧の行の形(Scope scope) throws Exception {
        Long scopeId = newScope(scope);
        Long template = saveTemplate(scope, scopeId, "用紙", FormStatus.PUBLISHED);
        Long owned = saveSubmission(scope, scopeId, template, MEMBER, SubmissionStatus.SUBMITTED);
        Long orphan = saveSubmission(scope, scopeId, template, null, SubmissionStatus.SUBMITTED);

        Reply reply = sendOk(ADMIN, SubmissionList.管理者の一覧.request(scope, scopeId, template));

        assertThat(reply.ids()).containsExactlyInAnyOrder(owned, orphan);
        for (JsonNode row : reply.body().at("/data")) {
            assertThat(row.at("/meta/submissionCountForUser").asInt()).isEqualTo(1);
            assertThat(row.at("/audit/createdAt").asText()).isNotBlank();
            assertThat(row.at("/audit/updatedAt").asText()).isNotBlank();
            if (row.get("id").asLong() == orphan) {
                assertThat(row.at("/meta/submittedBy").isNull()).isTrue();
            } else {
                assertThat(row.at("/meta/submittedBy").asLong()).isEqualTo(MEMBER);
            }
        }
    }

    // ═════════════ B13: 一括取得 ═════════════

    /** 提出を count 件足す。各行に2つの値と、管理者の一覧以外では行ごとに別のテンプレートを付ける。 */
    private void addSubmissions(Scope scope, Long scopeId, Long template, boolean sameTemplate, int count) {
        for (int i = 0; i < count; i++) {
            Long t = sameTemplate ? template : saveTemplate(scope, scopeId, "用紙" + i, FormStatus.PUBLISHED);
            Long id = saveSubmission(scope, scopeId, t, MEMBER, SubmissionStatus.DRAFT);
            saveTextValue(id, "k1", "v1-" + id);
            saveTextValue(id, "k2", "v2-" + id);
        }
    }

    private List<String> capture(SubmissionList list, Scope scope, Long scopeId, Long template, int expectedRows)
            throws Exception {
        // 件数がページの大きさに届くと総件数の SQL が1本増えるため、20件でも届かない大きさで測る
        MockHttpServletRequestBuilder request = list.request(scope, scopeId, template).param("size", "50");
        em.flush();
        em.clear();
        try (BoundSqlCapture.Window window = BoundSqlCapture.open()) {
            Reply reply = sendOk(list.viewer(), request);
            assertThat(reply.body().at("/data")).as("前提: 行数").hasSize(expectedRows);
            return window.statements();
        }
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("提出の一覧")
    @DisplayName("B13: 提出の一覧の SQL の回数は1件でも20件でも同じ（AC-20）")
    void SQLの回数は件数によらない(Scope scope, SubmissionList list) throws Exception {
        Long scopeId = newScope(scope);
        Long template = saveTemplate(scope, scopeId, "用紙", FormStatus.PUBLISHED);
        addSubmissions(scope, scopeId, template, list.managed(), 1);
        capture(list, scope, scopeId, template, 1); // キャッシュの有無で差が出ないように1回流す
        List<String> one = capture(list, scope, scopeId, template, 1);
        addSubmissions(scope, scopeId, template, list.managed(), 19);

        List<String> twenty = capture(list, scope, scopeId, template, 20);

        assertThat(one).as("前提: SQL を捕捉できている").anyMatch(sql -> sql.contains("form_submissions"));
        assertThat(twenty.size()).as("20件のときの SQL の回数（1件のとき %d 回）", one.size()).isEqualTo(one.size());
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("提出の一覧")
    @DisplayName("B13 回帰ガード: 0件なら回答値の取得をせず、自分の一覧・横断一覧ではテンプレートも取得しない")
    void 零件なら関連を取得しない(Scope scope, SubmissionList list) throws Exception {
        Long scopeId = newScope(scope);
        Long template = saveTemplate(scope, scopeId, "用紙", FormStatus.PUBLISHED);

        List<String> none = capture(list, scope, scopeId, template, 0);

        assertThat(none).anyMatch(sql -> sql.contains("form_submissions"));
        assertThat(none).noneMatch(sql -> sql.contains("form_submission_values"));
        if (!list.managed()) {
            assertThat(none).noneMatch(sql -> sql.contains("form_templates"));
        }
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("提出の一覧")
    @DisplayName("B13 回帰ガード: 各行の回答値はその提出のものだけで、回答の無い提出は空配列")
    void 回答値が行の間で混ざらない(Scope scope, SubmissionList list) throws Exception {
        Long scopeId = newScope(scope);
        Long template = saveTemplate(scope, scopeId, "用紙", FormStatus.PUBLISHED);
        addSubmissions(scope, scopeId, template, true, 3);
        Long empty = saveSubmission(scope, scopeId, template, MEMBER, SubmissionStatus.DRAFT);

        JsonNode data = sendOk(list.viewer(), list.request(scope, scopeId, template)).body().at("/data");

        assertThat(data).hasSize(4);
        for (JsonNode row : data) {
            long id = row.get("id").asLong();
            assertThat(row.get("values").isArray()).isTrue();
            if (id == empty) {
                assertThat(row.get("values")).isEmpty();
            } else {
                assertThat(row.get("values").findValuesAsText("textValue")).containsExactly("v1-" + id, "v2-" + id);
            }
        }
    }
}
