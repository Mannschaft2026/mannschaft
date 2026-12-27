package com.mannschaft.app.forms;

import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.forms.FormSubmissionTestData.Res;
import com.mannschaft.app.forms.FormSubmissionTestData.Scope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static com.mannschaft.app.forms.FormSubmissionTestData.field;
import static com.mannschaft.app.forms.FormSubmissionTestData.storedText;
import static com.mannschaft.app.forms.FormSubmissionTestData.text;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

/**
 * CMP-261226-0551 検分の指摘への決着 E1・E2・E4・E5・E6。
 *
 * <p>DisplayName の「回帰ガード」は修正前から green で、修正後も守る動き。</p>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("フォーム提出の検分指摘の契約（E1・E2・E4〜E6）")
class FormSubmissionReviewContractIT extends AbstractFormSubmissionContractIT {

    /**
     * 外部ストレージ（R2）の署名だけを差し替える（CI には保管先の鍵が無い）。認可・DB は実物のまま。
     * 型はインターフェースではなく {@link R2StorageService} にする。{@code StorageService} は S3 の実装もあり、
     * 本体へ注入されるのは R2 の Bean だから（PublicFileLinkContractIT と同じ構成）。
     */
    @MockitoBean
    private R2StorageService r2StorageService;

    // ── E1 ──

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("E1: PUT で回答だけを変えた下書きが、updatedAt が更新されて status=DRAFT&size=1 で返る")
    void E1_回答だけの更新で更新日時が進む(Scope scope) {
        Long templateId = data.template(scope, t -> t, field("name", FormFieldType.TEXT, false));
        Long older = data.submission(scope, templateId, SubmissionStatus.DRAFT, storedText("name", "古い値"));
        Long newer = data.submission(scope, templateId, SubmissionStatus.DRAFT, storedText("name", "別の値"));
        setUpdatedAt(older, LocalDateTime.of(2020, 1, 1, 0, 0));
        setUpdatedAt(newer, LocalDateTime.of(2021, 1, 1, 0, 0));

        Res updated = data.put(scope, older, false, List.of(text("name", "直した値")));
        assertThat(updated.status()).as(updated.body()).isEqualTo(200);
        assertThat(updated.data().at("/audit/updatedAt").asText())
                .as("応答の更新日時 %s", updated.body()).isGreaterThan("2021-01-02");

        Res list = data.call(HttpMethod.GET, data.owner, data.submissionsPath(scope.path, data.scopeId)
                + "/my?templateId=" + templateId + "&status=DRAFT&size=1", null);
        assertThat(list.data().get(0).get("id").asLong()).as(list.body()).isEqualTo(older);
    }

    private void setUpdatedAt(Long submissionId, LocalDateTime at) {
        data.inTx(() -> em.createNativeQuery("UPDATE form_submissions SET updated_at = :u WHERE id = :id")
                .setParameter("u", at).setParameter("id", submissionId).executeUpdate());
    }

    // ── E2 ──

    enum Operation {
        CREATE_DRAFT, CREATE_SUBMIT, PUT_DRAFT, PUT_SUBMIT, PUT_SUBMITTED_EDIT;

        boolean updates() {
            return this != CREATE_DRAFT && this != CREATE_SUBMIT;
        }
    }

    enum Violation { DUPLICATE_KEY, UNKNOWN_TYPE, TYPE_MISMATCH, FILE_KEY_ON_TEXT }

    static Stream<Arguments> violations() {
        return Arrays.stream(Scope.values()).flatMap(scope -> Arrays.stream(Operation.values())
                .flatMap(op -> Arrays.stream(Violation.values()).map(v -> Arguments.of(scope, op, v))));
    }

    static Stream<Arguments> operations() {
        return Arrays.stream(Scope.values())
                .flatMap(scope -> Arrays.stream(Operation.values()).map(op -> Arguments.of(scope, op)));
    }

    private static Map<String, Object> answer(String key, String type, String textValue, String fileKey) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("fieldKey", key);
        map.put("fieldType", type);
        map.put("textValue", textValue);
        map.put("fileKey", fileKey);
        return map;
    }

    private Long answerTemplate(Scope scope, boolean fileRequired) {
        return data.template(scope, t -> t.allowEditAfterSubmit(true),
                field("name", FormFieldType.TEXT, true), field("doc", FormFieldType.FILE, fileRequired));
    }

    /** PUT の対象になる提出を作る。 */
    private Long existing(Operation op, Scope scope, Long templateId) {
        return data.submission(scope, templateId,
                op == Operation.PUT_SUBMITTED_EDIT ? SubmissionStatus.SUBMITTED : SubmissionStatus.DRAFT,
                storedText("name", "元の値"));
    }

    private Res send(Operation op, Scope scope, Long templateId, Long id, List<Map<String, Object>> values) {
        return op.updates()
                ? data.put(scope, id, op == Operation.PUT_SUBMIT, values)
                : data.createSubmission(scope, templateId, op == Operation.CREATE_SUBMIT, values);
    }

    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("violations")
    @DisplayName("E2: 不正な回答は下書きでも 400 COMMON_001 で、値・状態・提出数とも変わらない")
    void E2_不正な回答を拒否する(Scope scope, Operation op, Violation violation) {
        Long templateId = answerTemplate(scope, false);
        List<Map<String, Object>> values = new ArrayList<>(List.of(text("name", "新しい値")));
        switch (violation) {
            case DUPLICATE_KEY -> values.add(text("name", "二重の値"));
            case UNKNOWN_TYPE -> values.add(answer("extra", "UNKNOWN", "x", null));
            case TYPE_MISMATCH -> values.add(answer("doc", "TEXT", "x", null));
            case FILE_KEY_ON_TEXT -> values.add(answer("extra", "TEXT", "x", "forms/any/key.pdf"));
        }
        Long id = op.updates() ? existing(op, scope, templateId) : null;
        String before = data.dump(templateId);

        Res res = send(op, scope, templateId, id, values);

        assertThat(res.error()).as(res.body()).isEqualTo("400 COMMON_001");
        assertThat(data.dump(templateId)).isEqualTo(before);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("operations")
    @DisplayName("E2 回帰ガード: テンプレートに無い fieldKey と、項目どおりの種類は通る")
    void E2_回帰ガード_テンプレートに無いキーは通る(Scope scope, Operation op) {
        Long templateId = answerTemplate(scope, false);

        Long id = op.updates() ? existing(op, scope, templateId) : null;

        Res res = send(op, scope, templateId, id, List.of(text("name", "新しい値"),
                answer("removed_field", "TEXTAREA", "以前の項目", null), answer("doc", "FILE", null, null)));

        assertThat(res.status()).as(res.body()).isIn(200, 201);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("E2 回帰ガード: 公開前のフォームへの不正な回答は、状態の拒否（409）が先")
    void E2_回帰ガード_状態の拒否が先(Scope scope) {
        Long templateId = data.template(scope, t -> t.status(FormStatus.CLOSED),
                field("name", FormFieldType.TEXT, true));

        Res res = data.createSubmission(scope, templateId, true, List.of(text("name", "a"), text("name", "b")));

        assertThat(res.error()).as(res.body()).isEqualTo("409 FORM_006");
    }

    // ── E4 ──

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("E4: /TEAM/・/ORGANIZATION/ の URL で作った提出を、画面の URL の管理者が承認できる")
    void E4_大文字のURLで作った提出を承認できる(Scope scope) {
        Long templateId = data.template(scope, t -> t.requiresApproval(true),
                field("name", FormFieldType.TEXT, true));
        Res created = data.call(HttpMethod.POST, data.owner,
                data.submissionsPath(scope.type.name(), data.scopeId),
                Map.of("templateId", templateId, "submitImmediately", true, "values", List.of(text("name", "値"))));
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        Long id = created.data().get("id").asLong();

        Res approved = data.call(HttpMethod.POST, data.admin, "/" + scope.path + "/" + data.scopeId
                + "/form-templates/" + templateId + "/submissions/" + id + "/approve", null);

        assertThat(approved.status()).as(approved.body()).isEqualTo(200);
        assertThat(data.status(id)).isEqualTo("APPROVED");
    }

    // ── E5 ──

    private Res uploadUrl(Scope scope, Long submissionId) {
        return data.call(HttpMethod.POST, data.owner,
                data.submissionsPath(scope.path, data.scopeId) + "/" + submissionId + "/upload-url",
                Map.of("fieldKey", "doc", "fileName", "a.pdf", "contentType", "application/pdf", "fileSize", 10));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("E5: 退会者の upload-url は 403（状態より先に在籍を見る）")
    void E5_退会者のuploadUrlは拒否(Scope scope) {
        Long templateId = answerTemplate(scope, false);
        Long draft = data.submission(scope, templateId, SubmissionStatus.DRAFT);
        Long submitted = data.submission(scope, templateId, SubmissionStatus.SUBMITTED);
        data.leave(scope);

        assertThat(uploadUrl(scope, draft).status()).isEqualTo(403);
        assertThat(uploadUrl(scope, submitted).status()).isEqualTo(403);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("E5 回帰ガード: 在籍する本人の upload-url は発行される")
    void E5_回帰ガード_在籍する本人は通る(Scope scope) {
        Long templateId = answerTemplate(scope, false);
        Long draft = data.submission(scope, templateId, SubmissionStatus.DRAFT);
        given(r2StorageService.generateUploadUrl(anyString(), anyString(), any(Duration.class)))
                .willAnswer(inv -> new PresignedUploadResult(
                        "https://r2.example.test/signed", inv.getArgument(0), 600));

        Res res = uploadUrl(scope, draft);

        assertThat(res.status()).as(res.body()).isEqualTo(200);
        assertThat(res.data().get("fileKey").asText()).startsWith("forms/");
    }

    // ── E6 ──

    private static Map<String, Object> fieldsBody(String type) {
        return Map.of("name", "種類の検査", "fields",
                List.of(Map.of("fieldKey", "other", "fieldLabel", "項目", "fieldType", type)));
    }

    private String templatesPath(Scope scope) {
        return "/" + scope.path + "/" + data.scopeId + "/form-templates";
    }

    private long templateCount(Scope scope) {
        return data.inTx(() -> ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM form_templates WHERE scope_type = :t AND scope_id = :s")
                .setParameter("t", scope.path).setParameter("s", data.scopeId).getSingleResult()).longValue());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("E6: 列挙に無い項目の種類は、作成・更新とも 400 COMMON_001")
    void E6_列挙に無い種類は400(Scope scope) {
        Res created = data.call(HttpMethod.POST, data.admin, templatesPath(scope), fieldsBody("UNKNOWN"));
        assertThat(created.error()).as(created.body()).isEqualTo("400 COMMON_001");
        assertThat(templateCount(scope)).isZero();

        for (FormStatus status : List.of(FormStatus.DRAFT, FormStatus.PUBLISHED)) {
            Long templateId = data.template(scope, t -> t.status(status), field("name", FormFieldType.TEXT, true));
            Res updated = data.call(HttpMethod.PUT, data.admin, templatesPath(scope) + "/" + templateId,
                    fieldsBody("UNKNOWN"));
            assertThat(updated.error()).as(updated.body()).isEqualTo("400 COMMON_001");
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("E6 回帰ガード: 列挙にある種類への更新は通る")
    void E6_回帰ガード_列挙にある種類は通る(Scope scope) {
        Long templateId = data.template(scope, t -> t.status(FormStatus.DRAFT),
                field("name", FormFieldType.TEXT, true));

        Res res = data.call(HttpMethod.PUT, data.admin, templatesPath(scope) + "/" + templateId,
                fieldsBody("NUMBER"));

        assertThat(res.status()).as(res.body()).isEqualTo(200);
    }

    // ── G5 ──

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("G5: 公開後に項目の種類が変わった下書き（任意項目）は、そのまま submit できる")
    void G5_種類が変わった下書きをsubmitできる(Scope scope) {
        Long templateId = data.template(scope, t -> t, field("amount", FormFieldType.NUMBER, false));
        Long id = data.submission(scope, templateId, SubmissionStatus.DRAFT, storedText("amount", "以前は文字"));

        Res res = data.submit(scope, id);

        assertThat(res.status()).as(res.body()).isEqualTo(200);
        assertThat(data.status(id)).isEqualTo("SUBMITTED");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("G5: 公開後に種類が変わった必須項目は、いまの種類で PUT すれば submit できる")
    void G5_種類が変わった下書きをPUTしてsubmitできる(Scope scope) {
        Long templateId = data.template(scope, t -> t, field("amount", FormFieldType.NUMBER, true));
        Long id = data.submission(scope, templateId, SubmissionStatus.DRAFT, storedText("amount", "以前は文字"));
        Map<String, Object> number = answer("amount", "NUMBER", null, null);
        number.put("numberValue", 12);

        Res saved = data.put(scope, id, false, List.of(number));
        assertThat(saved.status()).as(saved.body()).isEqualTo(200);
        Res submitted = data.submit(scope, id);

        assertThat(submitted.status()).as(submitted.body()).isEqualTo(200);
        assertThat(data.status(id)).isEqualTo("SUBMITTED");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("G5: 同じ fieldKey の回答が重複して保存済みの下書きは、そのまま submit できる")
    void G5_重複キーが保存済みの提出をsubmitできる(Scope scope) {
        Long templateId = data.template(scope, t -> t, field("name", FormFieldType.TEXT, true));
        Long id = data.submission(scope, templateId, SubmissionStatus.DRAFT,
                storedText("name", "一つ目"), storedText("name", "二つ目"));

        Res res = data.submit(scope, id);

        assertThat(res.status()).as(res.body()).isEqualTo(200);
        assertThat(data.status(id)).isEqualTo("SUBMITTED");
    }
}
