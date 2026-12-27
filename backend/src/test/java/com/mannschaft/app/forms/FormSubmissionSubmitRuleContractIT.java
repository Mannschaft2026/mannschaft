package com.mannschaft.app.forms;

import com.mannschaft.app.forms.FormSubmissionTestData.Res;
import com.mannschaft.app.forms.FormSubmissionTestData.Scope;
import com.mannschaft.app.forms.entity.FormSubmissionValueEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static com.mannschaft.app.forms.FormSubmissionTestData.field;
import static com.mannschaft.app.forms.FormSubmissionTestData.stored;
import static com.mannschaft.app.forms.FormSubmissionTestData.storedText;
import static com.mannschaft.app.forms.FormSubmissionTestData.text;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261226-0551 契約 B5〜B8 と追補 S1・S4: 公開中・締切・上限・必須の検査を、
 * 作成+即時提出 / PUT+即時提出 / submit の3経路で同じに扱う。
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("フォーム提出の規則の契約（B5〜B8・S1・S4）")
class FormSubmissionSubmitRuleContractIT extends AbstractFormSubmissionContractIT {

    private static final Map<String, String> ANSWER = Map.of("name", "提出する値");

    private Long limited(Scope scope, int max) {
        return data.template(scope, t -> t.maxSubmissionsPerUser(max), field("name", FormFieldType.TEXT, false));
    }

    private void assertRejected(SubmitPath path, Scope scope, Long templateId, Map<String, String> values, String error) {
        var attempt = prepare(path, scope, templateId, values);
        String before = data.dump(templateId);

        Res res = attempt.get();

        assertThat(res.error()).as(res.body()).isEqualTo(error);
        assertThat(data.dump(templateId)).as("値・状態・提出数とも変わらない").isEqualTo(before);
    }

    private void assertSubmitted(SubmitPath path, Scope scope, Long templateId, Map<String, String> values) {
        var attempt = prepare(path, scope, templateId, values);
        int before = data.submissionCount(templateId);

        Res res = attempt.get();

        assertThat(res.status()).as(res.body()).isEqualTo(path == SubmitPath.CREATE ? 201 : 200);
        Long id = res.data().path("id").asLong();
        assertThat(data.status(id)).isEqualTo("SUBMITTED");
        assertThat(data.texts(id)).containsExactlyInAnyOrderElementsOf(
                values.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toList());
        assertThat(data.submissionCount(templateId)).isEqualTo(before + 1);
    }

    // ── B5 ──────────────────────────────────────────────

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndPaths")
    @DisplayName("B5: 公開終了後の提出は3経路とも409 FORM_006で、値・状態・提出数が変わらない（PUT以外は回帰ガード）")
    void B5_公開終了後は409で不変(Scope scope, SubmitPath path) {
        Long templateId = data.template(scope, t -> t.status(FormStatus.CLOSED), field("name", FormFieldType.TEXT, false));
        assertRejected(path, scope, templateId, ANSWER, "409 FORM_006");
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndPaths")
    @DisplayName("B5: 締切を1秒過ぎた提出は3経路とも409 FORM_012で、値・状態・提出数が変わらない（PUT以外は回帰ガード）")
    void B5_締切経過後は409で不変(Scope scope, SubmitPath path) {
        Long templateId = data.template(scope, t -> t.deadline(LocalDateTime.now().minusSeconds(1)),
                field("name", FormFieldType.TEXT, false));
        assertRejected(path, scope, templateId, ANSWER, "409 FORM_012");
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndPaths")
    @DisplayName("B5（回帰ガード）: 締切の直前なら3経路とも提出でき、提出数が1増える")
    void B5_締切直前は提出できる(Scope scope, SubmitPath path) {
        Long templateId = data.template(scope, t -> t.deadline(LocalDateTime.now().plusMinutes(2)),
                field("name", FormFieldType.TEXT, false));
        assertSubmitted(path, scope, templateId, ANSWER);
    }

    // ── B6 / S1 ─────────────────────────────────────────

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndPaths")
    @DisplayName("B6: 提出済みが上限に達していれば3経路とも409 FORM_007で、値・状態・提出数が変わらない")
    void B6_上限到達は409で不変(Scope scope, SubmitPath path) {
        Long templateId = limited(scope, 1);
        data.submission(scope, templateId, SubmissionStatus.SUBMITTED);
        assertRejected(path, scope, templateId, ANSWER, "409 FORM_007");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SubmissionStatus.class, names = "DRAFT", mode = EnumSource.Mode.EXCLUDE)
    @DisplayName("B6: 下書き以外（提出済み・承認・却下・差戻し）は上限の件数に入り、下書きの作成も即時提出も409 FORM_007")
    void B6_下書き以外は件数に入る(SubmissionStatus existing) {
        Long templateId = limited(Scope.TEAM, 1);
        data.submission(Scope.TEAM, templateId, existing);
        String before = data.dump(templateId);

        for (boolean submitNow : new boolean[] {false, true}) {
            Res res = data.createSubmission(Scope.TEAM, templateId, submitNow, List.of(text("name", "値")));
            assertThat(res.error()).as(res.body()).isEqualTo("409 FORM_007");
        }

        assertThat(data.dump(templateId)).isEqualTo(before);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B6: 下書きは件数に数えない。上限1で下書きが2件あっても、下書きの作成も即時提出もできる")
    void B6_下書きだけでは上限に達しない(Scope scope) {
        Long templateId = limited(scope, 1);
        data.submission(scope, templateId, SubmissionStatus.DRAFT);
        data.submission(scope, templateId, SubmissionStatus.DRAFT);

        Res draft = data.createSubmission(scope, templateId, false, List.of(text("name", "値")));
        Res submitted = data.createSubmission(scope, templateId, true, List.of(text("name", "値")));

        assertThat(draft.status()).as(draft.body()).isEqualTo(201);
        assertThat(submitted.status()).as(submitted.body()).isEqualTo(201);
        assertThat(data.statuses(templateId)).containsExactly("DRAFT", "DRAFT", "DRAFT", "SUBMITTED");
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndPaths")
    @DisplayName("B6（回帰ガード）: 上限2で提出済みが1件なら、ちょうど2件目は3経路とも提出できる")
    void B6_上限ちょうどまで提出できる(Scope scope, SubmitPath path) {
        Long templateId = limited(scope, 2);
        data.submission(scope, templateId, SubmissionStatus.SUBMITTED);
        assertSubmitted(path, scope, templateId, ANSWER);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndPaths")
    @DisplayName("B6（回帰ガード）: 上限0は無制限。提出済みが3件あっても3経路とも提出できる")
    void B6_上限0は無制限(Scope scope, SubmitPath path) {
        Long templateId = limited(scope, 0);
        for (int i = 0; i < 3; i++) {
            data.submission(scope, templateId, SubmissionStatus.SUBMITTED);
        }
        assertSubmitted(path, scope, templateId, ANSWER);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(SubmitPath.class)
    @DisplayName("B6（回帰ガード）: 上限は利用者ごと。他の人の提出済みは自分の件数に入らない")
    void B6_他人の提出は数えない(SubmitPath path) {
        Long templateId = limited(Scope.TEAM, 1);
        data.submission("teams", templateId, data.member, SubmissionStatus.SUBMITTED, null);
        assertSubmitted(path, Scope.TEAM, templateId, ANSWER);
    }

    @ParameterizedTest(name = "上限{0}")
    @ValueSource(ints = {2, 1})
    @DisplayName("S1（回帰ガード）: 差戻しの再提出は上限を検査しない。上限ちょうどでも、公開後に上限を下げた後でも、PUTとsubmitの両方で再提出できる")
    void S1_差戻しの再提出は上限を検査しない(int max) {
        for (Scope scope : Scope.values()) {
            for (boolean viaPut : new boolean[] {true, false}) {
                Long templateId = limited(scope, max);
                data.submission(scope, templateId, SubmissionStatus.SUBMITTED);
                Long returned = data.submission(scope, templateId, SubmissionStatus.RETURNED, storedText("name", "元"));

                Res res = viaPut ? data.put(scope, returned, true, List.of(text("name", "直した")))
                        : data.submit(scope, returned);

                assertThat(res.status()).as(res.body()).isEqualTo(200);
                assertThat(data.status(returned)).isEqualTo("SUBMITTED");
            }
        }
    }

    // ── B7 ──────────────────────────────────────────────

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndPaths")
    @DisplayName("B7: 必須項目が空白だけなら3経路とも400 FORM_010で、下書きの値・状態・提出数が変わらない")
    void B7_必須が未入力なら400で不変(Scope scope, SubmitPath path) {
        Long templateId = data.template(scope, t -> t, field("name", FormFieldType.TEXT, true));
        assertRejected(path, scope, templateId, Map.of("name", "  "), "400 FORM_010");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(SubmitPath.class)
    @DisplayName("B7: 必須項目の値を1つも送らない・保存していない場合も3経路とも400 FORM_010で、何も変わらない")
    void B7_必須の値が無ければ400で不変(SubmitPath path) {
        Long templateId = data.template(Scope.TEAM, t -> t, field("name", FormFieldType.TEXT, true));
        assertRejected(path, Scope.TEAM, templateId, Map.of(), "400 FORM_010");
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndPaths")
    @DisplayName("B7（回帰ガード）: 必須項目を満たせば、任意項目が未入力でも3経路とも提出できる")
    void B7_必須を満たせば提出できる(Scope scope, SubmitPath path) {
        Long templateId = data.template(scope, t -> t, field("name", FormFieldType.TEXT, true),
                field("memo", FormFieldType.TEXTAREA, false));
        assertSubmitted(path, scope, templateId, ANSWER);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B7（回帰ガード）: 下書きの保存では必須を検査しない（作成もPUTも）")
    void B7_下書きは必須を検査しない(Scope scope) {
        Long templateId = data.template(scope, t -> t, field("name", FormFieldType.TEXT, true));

        Res created = data.createSubmission(scope, templateId, false, List.of(text("name", "")));
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        Res updated = data.put(scope, created.data().path("id").asLong(), false, List.of());

        assertThat(updated.status()).as(updated.body()).isEqualTo(200);
        assertThat(data.statuses(templateId)).containsExactly("DRAFT");
        assertThat(data.submissionCount(templateId)).isZero();
    }

    @Test
    @DisplayName("B7: values を送らない PUT+即時提出は、保存済みの値で必須を検査する（未入力なら400 FORM_010で不変）")
    void B7_valuesなしのPUT即時提出は保存済みの値で検査する() {
        Long templateId = data.template(Scope.TEAM, t -> t, field("name", FormFieldType.TEXT, true));
        Long filled = data.submission(Scope.TEAM, templateId, SubmissionStatus.DRAFT, storedText("name", "保存済み"));
        Res ok = data.put(Scope.TEAM, filled, true, null);
        assertThat(ok.status()).as(ok.body()).isEqualTo(200);
        assertThat(data.texts(filled)).containsExactly("name=保存済み");

        Long empty = data.submission(Scope.TEAM, templateId, SubmissionStatus.DRAFT, storedText("name", ""));
        String before = data.dump(templateId);
        Res ng = data.put(Scope.TEAM, empty, true, null);

        assertThat(ng.error()).as(ng.body()).isEqualTo("400 FORM_010");
        assertThat(data.dump(templateId)).isEqualTo(before);
    }

    private static Arguments type(FormFieldType type, String label,
                                  FormSubmissionValueEntity.FormSubmissionValueEntityBuilder<?, ?> value) {
        return Arguments.of(type, label, value);
    }

    /** 種類ごとの「未入力」。該当する列以外に値があっても未入力とみなす。 */
    static Stream<Arguments> missingValues() {
        Stream<Arguments> texts = Stream.of(FormFieldType.TEXT, FormFieldType.TEXTAREA, FormFieldType.SELECT,
                        FormFieldType.RADIO, FormFieldType.MULTI_SELECT, FormFieldType.SEAL)
                .flatMap(t -> Stream.of(type(t, "null", stored("q", t)),
                        type(t, "空文字", stored("q", t).textValue("")),
                        type(t, "空白だけ", stored("q", t).textValue(" \t"))));
        return Stream.concat(texts, Stream.of(
                type(FormFieldType.NUMBER, "文字の列だけ", stored("q", FormFieldType.NUMBER).textValue("5")),
                type(FormFieldType.DATE, "文字の列だけ", stored("q", FormFieldType.DATE).textValue("2026-12-26")),
                type(FormFieldType.CHECKBOX, "null", stored("q", FormFieldType.CHECKBOX)),
                type(FormFieldType.CHECKBOX, "オフ", stored("q", FormFieldType.CHECKBOX).textValue("false")),
                type(FormFieldType.FILE, "名前だけ", stored("q", FormFieldType.FILE).textValue("a.pdf")),
                type(FormFieldType.FILE, "空白だけ", stored("q", FormFieldType.FILE).fileKey(" ")),
                type(FormFieldType.SIGNATURE, "null", stored("q", FormFieldType.SIGNATURE))));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("missingValues")
    @DisplayName("B7: 種類ごとの未入力の判定。必須なら提出は400 FORM_010で下書きのまま")
    void B7_種類ごとの未入力は400(FormFieldType type, String label,
                                  FormSubmissionValueEntity.FormSubmissionValueEntityBuilder<?, ?> value) {
        Long templateId = data.template(Scope.TEAM, t -> t, field("q", type, true));
        Long id = data.submission(Scope.TEAM, templateId, SubmissionStatus.DRAFT, value);
        String before = data.dump(templateId);

        Res res = data.submit(Scope.TEAM, id);

        assertThat(res.error()).as(res.body()).isEqualTo("400 FORM_010");
        assertThat(data.dump(templateId)).isEqualTo(before);
    }

    static Stream<Arguments> filledValues() {
        Stream<Arguments> texts = Stream.of(FormFieldType.TEXT, FormFieldType.TEXTAREA, FormFieldType.SELECT,
                        FormFieldType.RADIO, FormFieldType.MULTI_SELECT, FormFieldType.SEAL)
                .map(t -> type(t, "文字", stored("q", t).textValue("a")));
        return Stream.concat(texts, Stream.of(
                type(FormFieldType.NUMBER, "0", stored("q", FormFieldType.NUMBER).numberValue(BigDecimal.ZERO)),
                type(FormFieldType.DATE, "日付", stored("q", FormFieldType.DATE).dateValue(LocalDate.of(2026, 12, 26))),
                type(FormFieldType.CHECKBOX, "オン", stored("q", FormFieldType.CHECKBOX).textValue("true")),
                type(FormFieldType.FILE, "添付", stored("q", FormFieldType.FILE).fileKey("forms/a.pdf")),
                type(FormFieldType.SIGNATURE, "署名", stored("q", FormFieldType.SIGNATURE).fileKey("forms/s.png")),
                type(FormFieldType.LABEL, "必須でも入力欄が無いので検査しない", stored("other", FormFieldType.TEXT))));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("filledValues")
    @DisplayName("B7（回帰ガード）: 種類ごとの入力済みの値なら必須でも提出できる（NUMBERの0は入力済み、LABELは検査しない）")
    void B7_種類ごとの入力済みは提出できる(FormFieldType type, String label,
                                          FormSubmissionValueEntity.FormSubmissionValueEntityBuilder<?, ?> value) {
        Long templateId = data.template(Scope.TEAM, t -> t, field("q", type, true));
        Long id = data.submission(Scope.TEAM, templateId, SubmissionStatus.DRAFT, value);

        Res res = data.submit(Scope.TEAM, id);

        assertThat(res.status()).as(res.body()).isEqualTo(200);
        assertThat(data.status(id)).isEqualTo("SUBMITTED");
    }

    // ── I1 ──────────────────────────────────────────────

    @ParameterizedTest(name = "{0} PUTで再提出={1}")
    @MethodSource("scopesAndResubmitPaths")
    @DisplayName("I1: 提出数は提出された提出の件数。差戻しの再提出（submit・PUT+即時提出）では増えない")
    void I1_差戻しの再提出は提出数を増やさない(Scope scope, boolean viaPut) {
        Long templateId = data.template(scope, t -> t.requiresApproval(true), field("name", FormFieldType.TEXT, false));
        Res created = data.createSubmission(scope, templateId, true, List.of(text("name", "元")));
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        assertThat(data.submissionCount(templateId)).isEqualTo(1);
        Long id = created.data().path("id").asLong();
        Res returned = data.call(HttpMethod.POST, data.admin, "/" + scope.path + "/" + data.scopeId
                + "/form-templates/" + templateId + "/submissions/" + id + "/return", null);
        assertThat(returned.status()).as(returned.body()).isEqualTo(200);

        Res res = viaPut ? data.put(scope, id, true, List.of(text("name", "直した"))) : data.submit(scope, id);

        assertThat(res.status()).as(res.body()).isEqualTo(200);
        assertThat(data.status(id)).isEqualTo("SUBMITTED");
        assertThat(data.submissionCount(templateId)).isEqualTo(1);
    }

    static Stream<Arguments> scopesAndResubmitPaths() {
        return Stream.of(Scope.values())
                .flatMap(scope -> Stream.of(Arguments.of(scope, false), Arguments.of(scope, true)));
    }

    // ── B8 / S4 ─────────────────────────────────────────

    private Long editableAfterSubmit(Scope scope) {
        return data.template(scope, t -> t.allowEditAfterSubmit(true).maxSubmissionsPerUser(1)
                        .deadline(LocalDateTime.now().minusDays(1)),
                field("name", FormFieldType.TEXT, true), field("memo", FormFieldType.TEXT, false));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B8（回帰ガード）: 提出後の編集を許すフォームなら、締切後・上限到達後でも提出済みを編集でき、状態と提出数は変わらない")
    void B8_提出済みの編集は締切と上限を検査しない(Scope scope) {
        for (boolean submitNow : new boolean[] {false, true}) {
            Long templateId = editableAfterSubmit(scope);
            Long id = data.submission(scope, templateId, SubmissionStatus.SUBMITTED, storedText("name", "元"));

            Res res = data.put(scope, id, submitNow, List.of(text("name", "直した")));

            assertThat(res.status()).as(res.body()).isEqualTo(200);
            assertThat(data.texts(id)).containsExactly("name=直した");
            assertThat(data.status(id)).isEqualTo("SUBMITTED");
            assertThat(data.submissionCount(templateId)).isZero();
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SubmissionStatus.class, names = {"SUBMITTED"})
    @DisplayName("S4: 提出済みの編集で、入力してあった必須項目を消すと400 FORM_010で、値は変わらない（空にする・項目を送らない）")
    void S4_満たしていた必須は消せない(SubmissionStatus status) {
        for (Scope scope : Scope.values()) {
            Long templateId = editableAfterSubmit(scope);
            Long id = data.submission(scope, templateId, status, storedText("name", "元"), storedText("memo", "控え"));
            String before = data.dump(templateId);

            for (var values : List.of(List.of(text("name", " "), text("memo", "控え")), List.of(text("memo", "控え")))) {
                Res res = data.put(scope, id, false, values);
                assertThat(res.error()).as(res.body()).isEqualTo("400 FORM_010");
                assertThat(data.dump(templateId)).isEqualTo(before);
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("S4（回帰ガード）: 元から未入力だった必須項目は、提出済みの編集を塞がない")
    void S4_元から未入力の必須は編集を塞がない(Scope scope) {
        Long templateId = editableAfterSubmit(scope);
        Long id = data.submission(scope, templateId, SubmissionStatus.SUBMITTED, storedText("memo", "元"));

        Res res = data.put(scope, id, false, List.of(text("memo", "直した")));

        assertThat(res.status()).as(res.body()).isEqualTo(200);
        assertThat(data.texts(id)).containsExactly("memo=直した");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("S4・B8（回帰ガード）: values を送らない PUT は検査せず、提出済みの値を据え置く")
    void S4_valuesなしのPUTは値を据え置く(Scope scope) {
        Long templateId = editableAfterSubmit(scope);
        Long filled = data.submission(scope, templateId, SubmissionStatus.SUBMITTED, storedText("name", "元"));
        Long missing = data.submission(scope, templateId, SubmissionStatus.SUBMITTED, storedText("memo", "控え"));

        for (Long id : List.of(filled, missing)) {
            Res res = data.put(scope, id, false, null);
            assertThat(res.status()).as(res.body()).isEqualTo(200);
        }

        assertThat(data.texts(filled)).containsExactly("name=元");
        assertThat(data.texts(missing)).containsExactly("memo=控え");
    }

    @Test
    @DisplayName("B8（回帰ガード）: 提出後の編集を許さないフォームの提出済みは409 FORM_008で、値は変わらない")
    void B8_編集を許さないフォームは409() {
        Long templateId = data.template(Scope.TEAM, t -> t, field("name", FormFieldType.TEXT, false));
        Long id = data.submission(Scope.TEAM, templateId, SubmissionStatus.SUBMITTED, storedText("name", "元"));
        String before = data.dump(templateId);

        assertThat(data.put(Scope.TEAM, id, false, List.of(text("name", "直した"))).error()).isEqualTo("409 FORM_008");

        assertThat(data.dump(templateId)).isEqualTo(before);
    }

    // ── M1 / M2: 削除は下書きだけ、提出後の編集は SUBMITTED だけ ─────────

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("M1: 上限1で提出済みの人は、削除して出し直すことができない")
    void M1_削除して出し直せない(Scope scope) {
        Long templateId = data.template(scope, t -> t.maxSubmissionsPerUser(1),
                field("name", FormFieldType.TEXT, true));
        Res first = data.createSubmission(scope, templateId, true, List.of(text("name", "元")));
        assertThat(first.status()).as(first.body()).isEqualTo(201);
        Long id = first.data().path("id").asLong();

        Res removed = data.call(HttpMethod.DELETE, data.owner,
                data.submissionsPath(scope.path, data.scopeId) + "/" + id, null);
        Res again = data.createSubmission(scope, templateId, true, List.of(text("name", "別")));

        assertThat(removed.error()).as(removed.body()).isEqualTo("409 FORM_005");
        assertThat(again.error()).as(again.body()).isEqualTo("409 FORM_007");
        assertThat(data.statuses(templateId)).containsExactly("SUBMITTED");
        assertThat(data.submissionCount(templateId)).isEqualTo(1);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SubmissionStatus.class, names = {"APPROVED", "REJECTED"})
    @DisplayName("M2: 提出後の編集を許すフォームでも、承認前でない提出は409 FORM_005で値が変わらない")
    void M2_承認後は編集できない(SubmissionStatus status) {
        for (Scope scope : Scope.values()) {
            Long templateId = editableAfterSubmit(scope);
            Long id = data.submission(scope, templateId, status, storedText("name", "元"));
            String before = data.dump(templateId);

            for (boolean submitNow : new boolean[] {false, true}) {
                Res res = data.put(scope, id, submitNow, List.of(text("name", "直した")));
                assertThat(res.error()).as(res.body()).isEqualTo("409 FORM_005");
            }
            Res withoutValues = data.put(scope, id, false, null);

            assertThat(withoutValues.error()).as(withoutValues.body()).isEqualTo("409 FORM_005");
            assertThat(data.dump(templateId)).isEqualTo(before);
        }
    }
}
