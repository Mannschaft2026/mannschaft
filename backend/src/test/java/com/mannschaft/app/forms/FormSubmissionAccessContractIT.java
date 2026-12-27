package com.mannschaft.app.forms;

import com.mannschaft.app.forms.FormSubmissionTestData.Res;
import com.mannschaft.app.forms.FormSubmissionTestData.Scope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpMethod;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static com.mannschaft.app.forms.FormSubmissionTestData.field;
import static com.mannschaft.app.forms.FormSubmissionTestData.putBody;
import static com.mannschaft.app.forms.FormSubmissionTestData.storedText;
import static com.mannschaft.app.forms.FormSubmissionTestData.text;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261226-0551 契約 B1〜B4・B10: 提出の閲覧・更新・提出・削除・作成のスコープ照合と本人・在籍の検査。
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("フォーム提出の認可契約（B1〜B4・B10）")
class FormSubmissionAccessContractIT extends AbstractFormSubmissionContractIT {

    /** 本人が既存の提出に対して行う書き込み。 */
    enum Write { PUT, PUT_AND_SUBMIT, SUBMIT, DELETE }

    private Res write(Write op, Long userId, String scopeType, Long scopeId, Long submissionId) {
        String path = data.submissionsPath(scopeType, scopeId) + "/" + submissionId;
        return switch (op) {
            case PUT -> data.call(HttpMethod.PUT, userId, path, putBody(false, List.of(text("name", "書き換え"))));
            case PUT_AND_SUBMIT -> data.call(HttpMethod.PUT, userId, path, putBody(true, List.of(text("name", "書き換え"))));
            case SUBMIT -> data.call(HttpMethod.POST, userId, path + "/submit", null);
            case DELETE -> data.call(HttpMethod.DELETE, userId, path, null);
        };
    }

    static Stream<Arguments> scopesAndWrites() {
        return Arrays.stream(Scope.values())
                .flatMap(scope -> Arrays.stream(Write.values()).map(op -> Arguments.of(scope, op)));
    }

    private Long template(Scope scope) {
        return data.template(scope, t -> t, field("name", FormFieldType.TEXT, false));
    }

    private Long draft(Scope scope, Long templateId) {
        return data.submission(scope, templateId, SubmissionStatus.DRAFT, storedText("name", "元の値"));
    }

    // ── B1 ──────────────────────────────────────────────

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndWrites")
    @DisplayName("B1: 在籍する別のチーム・組織のURLで自分の提出を操作すると404 FORM_002で、何も変わらない")
    void B1_別スコープのURLは404で不変(Scope scope, Write op) {
        Long templateId = template(scope);
        Long id = draft(scope, templateId);
        String before = data.dump(templateId);

        Res res = write(op, data.owner, scope.path, scope == Scope.TEAM ? data.otherTeamId : data.otherOrgId, id);

        assertThat(res.error()).as(res.body()).isEqualTo("404 FORM_002");
        assertThat(data.dump(templateId)).isEqualTo(before);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndWrites")
    @DisplayName("B1: 番号が同じでも種別（チーム／組織）が違うURLは404 FORM_002で、何も変わらない")
    void B1_同じ番号で種別違いのURLは404で不変(Scope scope, Write op) {
        Long templateId = template(scope);
        Long id = draft(scope, templateId);
        String before = data.dump(templateId);

        Res res = write(op, data.owner, scope.other().path, data.scopeId, id);

        assertThat(res.error()).as(res.body()).isEqualTo("404 FORM_002");
        assertThat(data.dump(templateId)).isEqualTo(before);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndWrites")
    @DisplayName("B1（回帰ガード）: 正しいURLなら本人は操作でき、種別の別表記（teams と TEAM）は同じとみなす")
    void B1_本人は正しいURLと別表記で操作できる(Scope scope, Write op) {
        Long templateId = template(scope);
        for (String scopeType : List.of(scope.path, scope.name())) {
            Long id = draft(scope, templateId);

            Res res = write(op, data.owner, scopeType, data.scopeId, id);

            assertThat(res.status()).as("%s: %s", scopeType, res.body()).isEqualTo(op == Write.DELETE ? 204 : 200);
            assertThat(data.deleted(id)).isEqualTo(op == Write.DELETE);
            assertThat(data.status(id)).isEqualTo(
                    op == Write.SUBMIT || op == Write.PUT_AND_SUBMIT ? "SUBMITTED" : "DRAFT");
            assertThat(data.texts(id)).containsExactly(
                    op == Write.PUT || op == Write.PUT_AND_SUBMIT ? "name=書き換え" : "name=元の値");
        }
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndWrites")
    @DisplayName("B1（回帰ガード）: 他人の提出は同じスコープの管理者でも操作できず404 FORM_002で、何も変わらない")
    void B1_他人の提出は管理者でも操作できない(Scope scope, Write op) {
        Long templateId = template(scope);
        Long id = draft(scope, templateId);
        String before = data.dump(templateId);

        for (Long other : List.of(data.member, data.admin)) {
            assertThat(write(op, other, scope.path, data.scopeId, id).error()).isEqualTo("404 FORM_002");
        }

        assertThat(data.dump(templateId)).isEqualTo(before);
    }

    // ── B2 ──────────────────────────────────────────────

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndWrites")
    @DisplayName("B2: 退会者は自分の提出も操作できず、提出の作成と同じ拒否（403 COMMON_002）で、何も変わらない")
    void B2_退会者は作成と同じ拒否で不変(Scope scope, Write op) {
        Long templateId = template(scope);
        Long id = draft(scope, templateId);
        data.leave(scope);
        String before = data.dump(templateId);
        Res create = data.createSubmission(scope, templateId, false, List.of());
        assertThat(create.error()).as("前提: 作成の拒否応答").isEqualTo("403 COMMON_002");

        Res res = write(op, data.owner, scope.path, data.scopeId, id);

        assertThat(res.error()).as(res.body()).isEqualTo(create.error());
        assertThat(data.dump(templateId)).isEqualTo(before);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndWrites")
    @DisplayName("B2（回帰ガード）: 在籍しない人が他人の提出を操作すると404 FORM_002（在籍より本人確認が先。存在を教えない）")
    void B2_本人確認は在籍確認より先(Scope scope, Write op) {
        Long templateId = template(scope);
        Long id = draft(scope, templateId);
        String before = data.dump(templateId);

        assertThat(write(op, data.outsider, scope.path, data.scopeId, id).error()).isEqualTo("404 FORM_002");

        assertThat(data.dump(templateId)).isEqualTo(before);
    }

    // ── B3 ──────────────────────────────────────────────

    private Res detail(Long userId, String scopeType, Long scopeId, Long id) {
        return data.call(HttpMethod.GET, userId, data.submissionsPath(scopeType, scopeId) + "/" + id, null);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B3: 同じスコープの別の一般メンバーが他人の提出の詳細を見ると404 FORM_002で、回答を返さない")
    void B3_他人の詳細は一般メンバーに404(Scope scope) {
        Long id = data.submission(scope, template(scope), SubmissionStatus.SUBMITTED, storedText("name", "秘密の回答"));

        Res res = detail(data.member, scope.path, data.scopeId, id);

        assertThat(res.error()).as(res.body()).isEqualTo("404 FORM_002");
        assertThat(res.body()).doesNotContain("秘密の回答");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B3: SYSTEM_ADMIN を特別扱いしない。一般メンバーとして在籍するSYSTEM_ADMINにも他人の提出の詳細は404 FORM_002")
    void B3_在籍するSYSTEM_ADMINも404(Scope scope) {
        Long id = data.submission(scope, template(scope), SubmissionStatus.SUBMITTED, storedText("name", "秘密の回答"));

        Res res = detail(data.systemAdminMember, scope.path, data.scopeId, id);

        assertThat(res.error()).as(res.body()).isEqualTo("404 FORM_002");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B3（回帰ガード）: 本人・ADMIN・DEPUTY_ADMIN は提出済みも下書きも詳細を200で見られる")
    void B3_本人と管理者は200(Scope scope) {
        Long templateId = template(scope);
        for (SubmissionStatus status : List.of(SubmissionStatus.SUBMITTED, SubmissionStatus.DRAFT)) {
            Long id = data.submission(scope, templateId, status, storedText("name", "回答"));
            for (Long viewer : List.of(data.owner, data.admin, data.deputy)) {
                Res res = detail(viewer, scope.path, data.scopeId, id);
                assertThat(res.status()).as(res.body()).isEqualTo(200);
                assertThat(res.data().at("/values/0/textValue").asText()).isEqualTo("回答");
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B3（回帰ガード）: 在籍しない人・在籍しないSYSTEM_ADMIN・退会した本人は従来どおり403 COMMON_002")
    void B3_非在籍者は従来の拒否(Scope scope) {
        Long id = data.submission(scope, template(scope), SubmissionStatus.SUBMITTED, storedText("name", "回答"));
        data.leave(scope);

        for (Long viewer : List.of(data.outsider, data.systemAdminOutsider, data.owner)) {
            assertThat(detail(viewer, scope.path, data.scopeId, id).error()).isEqualTo("403 COMMON_002");
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B3（回帰ガード）: 別スコープ・同じ番号の種別違いのURLは、本人でも404 FORM_002")
    void B3_別スコープのURLは404(Scope scope) {
        Long id = data.submission(scope, template(scope), SubmissionStatus.SUBMITTED, storedText("name", "回答"));

        assertThat(detail(data.owner, scope.path, scope == Scope.TEAM ? data.otherTeamId : data.otherOrgId, id).error())
                .isEqualTo("404 FORM_002");
        assertThat(detail(data.owner, scope.other().path, data.scopeId, id).error()).isEqualTo("404 FORM_002");
        assertThat(detail(data.admin, scope.other().path, data.scopeId, id).error()).isEqualTo("404 FORM_002");
    }

    // ── B4 ──────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B4: 別のチーム・組織のテンプレートでの提出は、下書きも即時提出も404 FORM_001で、提出数も行数も変わらない")
    void B4_別スコープのテンプレートは404で不変(Scope scope) {
        Long otherId = scope == Scope.TEAM ? data.otherTeamId : data.otherOrgId;
        Long templateId = data.template(scope.path, otherId, t -> t, field("name", FormFieldType.TEXT, false));
        assertRejectedCreate(scope, templateId);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B4: 番号が同じでも種別（チーム／組織）が違うテンプレートでの提出は404 FORM_001で、提出数も行数も変わらない")
    void B4_同じ番号で種別違いのテンプレートは404で不変(Scope scope) {
        assertRejectedCreate(scope, template(scope.other()));
    }

    private void assertRejectedCreate(Scope scope, Long templateId) {
        String before = data.dump(templateId);
        for (boolean submitNow : new boolean[] {false, true}) {
            Res res = data.createSubmission(scope, templateId, submitNow, List.of(text("name", "値")));
            assertThat(res.error()).as(res.body()).isEqualTo("404 FORM_001");
            assertThat(data.dump(templateId)).isEqualTo(before);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B4（回帰ガード）: 自分のスコープのテンプレートなら下書きも即時提出も201で保存される")
    void B4_自スコープのテンプレートは201(Scope scope) {
        Long templateId = template(scope);

        assertThat(data.createSubmission(scope, templateId, false, List.of(text("name", "a"))).status()).isEqualTo(201);
        assertThat(data.createSubmission(scope, templateId, true, List.of(text("name", "b"))).status()).isEqualTo(201);

        assertThat(data.statuses(templateId)).containsExactly("DRAFT", "SUBMITTED");
        assertThat(data.submissionCount(templateId)).isEqualTo(1);
    }

    // ── B10 ─────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B10: 本人が削除できるのは下書き（204）だけ。ほかの状態は409 FORM_005（仕様 F05.7「論理削除は DRAFT のみ」）")
    void B10_本人が削除できるのは下書きだけ(Scope scope) {
        Long templateId = template(scope);
        for (SubmissionStatus status : SubmissionStatus.values()) {
            Long id = data.submission(scope, templateId, status);
            Res res = write(Write.DELETE, data.owner, scope.path, data.scopeId, id);
            if (status == SubmissionStatus.DRAFT) {
                assertThat(res.status()).isEqualTo(204);
                assertThat(data.deleted(id)).isTrue();
            } else {
                assertThat(res.error()).as(res.body()).isEqualTo("409 FORM_005");
                assertThat(data.deleted(id)).isFalse();
            }
        }
    }
}
