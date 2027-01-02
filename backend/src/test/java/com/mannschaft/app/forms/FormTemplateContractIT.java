package com.mannschaft.app.forms;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.support.test.BoundSqlCapture;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.EncodedResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.context.transaction.BeforeTransaction;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * フォームテンプレートの契約テスト（CMP-261226-0551 契約書 B13〜B17・試練）。
 *
 * <p>DisplayName の「回帰ガード」は実装前から green で、変更後も守る動き。それ以外は規則が未実装のため
 * 実装前は red になる。FORM_023 は実装前に存在しないので文字列で検査する。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("フォームテンプレート 契約テスト（B13〜B17）")
class FormTemplateContractIT extends FormContractITSupport {

    private static final Long ADMIN = 926122711L;
    private static final String INVALID_FIELD_OPTIONS = "FORM_023";
    private static final LocalDateTime DEADLINE = LocalDateTime.of(2031, 3, 4, 5, 6);

    @Autowired private PlatformTransactionManager transactionManager;

    private final Map<Scope, Long> committedScopes = new EnumMap<>(Scope.class);

    @BeforeTransaction
    void createCommittedScopes() {
        // 親の PRIMARY 照会と、テスト取引の一覧・認可の双方から参照できるよう先に確定する。
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            for (Scope scope : Scope.values()) {
                committedScopes.put(scope, insertScope(scope, "用紙管理"));
            }
        });
    }

    @BeforeEach
    void setUp() {
        openFeatureInTestTransaction();
        MembershipTestHelper.insertActiveUser(em, ADMIN);
    }

    private Long newScope(Scope scope) {
        Long scopeId = committedScopes.get(scope);
        joinAsAdmin(scope, scopeId, ADMIN);
        return scopeId;
    }

    @AfterTransaction
    void deleteCommittedScopes() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            committedScopes.forEach((scope, id) -> {
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, scope.name(), id);
                em.createNativeQuery("DELETE FROM " + scope.path + " WHERE id = :id")
                        .setParameter("id", id).executeUpdate();
            });
        });
    }

    private static String base(Scope scope, Long scopeId) {
        return "/api/v1/" + scope.path + "/" + scopeId + "/form-templates";
    }

    private Reply publish(Scope scope, Long scopeId, Long templateId) throws Exception {
        return send(ADMIN, post(base(scope, scopeId) + "/" + templateId + "/publish"));
    }

    private Reply create(Scope scope, Long scopeId, Map<String, Object> body) throws Exception {
        return send(ADMIN, json(post(base(scope, scopeId)), body));
    }

    private Reply update(Scope scope, Long scopeId, Long templateId, Map<String, Object> body) throws Exception {
        return send(ADMIN, json(put(base(scope, scopeId) + "/" + templateId), body));
    }

    private static Map<String, Object> field(String key, FormFieldType type, String optionsJson) {
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("fieldKey", key);
        field.put("fieldLabel", "項目 " + key);
        field.put("fieldType", type.name());
        field.put("optionsJson", optionsJson);
        return field;
    }

    /** DB に保存された optionsJson（SQL の NULL は Java の null）。 */
    private List<String> storedOptions(Long templateId) {
        em.flush();
        em.clear();
        List<String> result = new ArrayList<>();
        for (Object raw : em.createNativeQuery("SELECT CAST(options_json AS CHAR) FROM form_template_fields "
                + "WHERE template_id = :id ORDER BY sort_order, id").setParameter("id", templateId).getResultList()) {
            result.add((String) raw);
        }
        return result;
    }

    // ═════════════ B14: 公開時の選択肢の検査 ═════════════

    private static final FormFieldType[] CHOICE_TYPES =
            {FormFieldType.SELECT, FormFieldType.RADIO, FormFieldType.MULTI_SELECT};

    /** 公開できない選択肢（名前 → 保存されている値）。JSON として壊れた値は JSON 列に保存できないので含まない。 */
    private static Map<String, String> unpublishableOptions() {
        Map<String, String> options = new LinkedHashMap<>();
        options.put("未設定", null);
        options.put("JSONのnull", "null");
        options.put("空配列", "[]");
        options.put("オブジェクト", "{\"a\":\"A\"}");
        options.put("文字列ひとつ", "\"A\"");
        options.put("空文字列", "\"\"");
        options.put("数値配列", "[1,2]");
        options.put("真偽値配列", "[true]");
        options.put("文字と数値の混在", "[\"A\",2]");
        options.put("null要素", "[\"A\",null]");
        options.put("空文字の要素", "[\"A\",\"\"]");
        options.put("空白だけの要素", "[\"A\",\"  \"]");
        options.put("全角空白だけの要素", "[\"A\",\"\u3000\"]");
        options.put("重複", "[\"A\",\"B\",\"A\"]");
        options.put("前後の空白だけ違う重複", "[\"A\",\" A\"]");
        options.put("オブジェクトの配列", "[{\"label\":\"A\"}]");
        options.put("入れ子の配列", "[[\"A\"]]");
        return options;
    }

    static Stream<Arguments> 公開できない選択肢() {
        return Stream.of(Scope.values()).flatMap(scope -> Arrays.stream(CHOICE_TYPES).flatMap(type ->
                unpublishableOptions().entrySet().stream().map(e -> Arguments.of(scope, type, e.getKey(), e.getValue()))));
    }

    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("公開できない選択肢")
    @DisplayName("B14: 選択肢が不正な SELECT/RADIO/MULTI_SELECT があると公開は 400 FORM_023 で、DRAFT のまま（AC-5・AC-27）")
    void 選択肢が不正なら公開できない(Scope scope, FormFieldType type, String label, String options) throws Exception {
        Long scopeId = newScope(scope);
        Long template = saveTemplate(scope, scopeId, "用紙", FormStatus.DRAFT);
        saveField(template, "ok", FormFieldType.SELECT, "[\"A\",\"B\"]", 0);
        saveField(template, "text", FormFieldType.TEXT, null, 1);
        saveField(template, "bad", type, options, 2);

        Reply reply = publish(scope, scopeId, template);

        assertRejected(reply, 400, INVALID_FIELD_OPTIONS);
        assertThat(templateColumn(template, "status")).isEqualTo("DRAFT");
        assertThat(templateColumn(template, "published_at")).isNull();
    }

    static Stream<Arguments> 公開できる選択肢() {
        return Stream.of(Scope.values()).flatMap(scope -> Arrays.stream(CHOICE_TYPES).flatMap(type ->
                Stream.of("[\"A\"]", "[\"はい\",\"いいえ\",\"1\"]").map(options -> Arguments.of(scope, type, options))));
    }

    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("公開できる選択肢")
    @DisplayName("B14 回帰ガード: 空白でない文字列だけ・1件以上・重複なしの選択肢なら公開できる")
    void 選択肢が正しければ公開できる(Scope scope, FormFieldType type, String options) throws Exception {
        Long scopeId = newScope(scope);
        Long template = saveTemplate(scope, scopeId, "用紙", FormStatus.DRAFT);
        saveField(template, "choice", type, options, 0);

        Reply reply = publish(scope, scopeId, template);

        assertThat(reply.status()).as("応答 %s", reply.body()).isEqualTo(200);
        em.flush();
        assertThat(templateColumn(template, "status")).isEqualTo("PUBLISHED");
    }

    static Stream<Arguments> 選択肢を使わない種類() {
        List<FormFieldType> choices = List.of(CHOICE_TYPES);
        return Stream.of(FormFieldType.values()).filter(type -> !choices.contains(type))
                .flatMap(type -> Stream.of(null, "[]").map(options -> Arguments.of(type, options)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("選択肢を使わない種類")
    @DisplayName("B14 回帰ガード: 選択肢を使わない種類の項目は、選択肢が無くても公開できる")
    void 選択肢を使わない種類は検査しない(FormFieldType type, String options) throws Exception {
        Long scopeId = newScope(Scope.TEAM);
        Long template = saveTemplate(Scope.TEAM, scopeId, "用紙", FormStatus.DRAFT);
        saveField(template, "plain", type, options, 0);

        assertThat(publish(Scope.TEAM, scopeId, template).status()).isEqualTo(200);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B14 回帰ガード: 項目が無ければ 400 FORM_009、公開済みなら 409 FORM_004（選択肢の検査より先）")
    void 既存の公開条件は変わらない(Scope scope) throws Exception {
        Long scopeId = newScope(scope);
        Long empty = saveTemplate(scope, scopeId, "項目なし", FormStatus.DRAFT);
        Long published = saveTemplate(scope, scopeId, "公開済み", FormStatus.PUBLISHED);
        saveField(published, "legacy", FormFieldType.SELECT, null, 0);

        assertRejected(publish(scope, scopeId, empty), 400, "FORM_009");
        assertRejected(publish(scope, scopeId, published), 409, "FORM_004");
    }

    // ═════════════ B14: 作成・更新では JSON として壊れたものだけを拒否する ═════════════

    static Stream<Arguments> 壊れたJSON() {
        return Stream.of(Scope.values()).flatMap(scope -> Stream.of(
                Arguments.of(scope, FormFieldType.SELECT, "[\"A\""),
                Arguments.of(scope, FormFieldType.RADIO, "A,B"),
                Arguments.of(scope, FormFieldType.MULTI_SELECT, "['A']"),
                Arguments.of(scope, FormFieldType.SELECT, "[\"A\",]"),
                // 先頭だけ読むと正しく見える値
                Arguments.of(scope, FormFieldType.SELECT, "[\"A\"] [\"B\"]"),
                Arguments.of(scope, FormFieldType.SELECT, "[\"A\"] x"),
                Arguments.of(scope, FormFieldType.TEXT, "{")));
    }

    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("壊れたJSON")
    @DisplayName("B14: 作成で optionsJson が JSON として壊れていれば 400 FORM_023")
    void 作成は壊れたJSONを拒否する(Scope scope, FormFieldType type, String options) throws Exception {
        Long scopeId = newScope(scope);

        Reply reply = create(scope, scopeId, Map.of("name", "用紙", "fields", List.of(
                field("ok", FormFieldType.SELECT, "[\"A\"]"), field("bad", type, options))));

        assertRejected(reply, 400, INVALID_FIELD_OPTIONS);
    }

    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("壊れたJSON")
    @DisplayName("B14: 更新で optionsJson が JSON として壊れていれば 400 FORM_023")
    void 更新は壊れたJSONを拒否する(Scope scope, FormFieldType type, String options) throws Exception {
        Long scopeId = newScope(scope);
        Long template = saveTemplate(scope, scopeId, "用紙", FormStatus.DRAFT);
        saveField(template, "old", FormFieldType.SELECT, "[\"旧\"]", 0);

        Reply reply = update(scope, scopeId, template, Map.of("fields", List.of(
                field("ok", FormFieldType.SELECT, "[\"A\"]"), field("bad", type, options))));

        assertRejected(reply, 400, INVALID_FIELD_OPTIONS);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B14: 作成・更新とも、空文字の optionsJson は null として保存する")
    void 空文字はnullとして保存する(Scope scope) throws Exception {
        Long scopeId = newScope(scope);
        Map<String, Object> body = Map.of("name", "用紙", "fields", List.of(field("choice", FormFieldType.SELECT, "")));

        Reply created = create(scope, scopeId, body);

        assertThat(created.status()).as("作成の応答 %s", created.body()).isEqualTo(201);
        assertThat(created.body().at("/data/fields/0/optionsJson").isNull()).isTrue();
        assertThat(storedOptions(created.body().at("/data/id").asLong())).containsExactly((String) null);

        Long existing = saveTemplate(scope, scopeId, "既存", FormStatus.DRAFT);
        saveField(existing, "old", FormFieldType.SELECT, "[\"旧\"]", 0);

        Reply updated = update(scope, scopeId, existing, body);

        assertThat(updated.status()).as("更新の応答 %s", updated.body()).isEqualTo(200);
        assertThat(updated.body().at("/data/fields/0/optionsJson").isNull()).isTrue();
        assertThat(storedOptions(existing)).containsExactly((String) null);
    }

    static Stream<Arguments> 空白だけの選択肢() {
        return Stream.of(Scope.values()).flatMap(scope ->
                Stream.of("  ", "\n\t ").map(blank -> Arguments.of(scope, blank)));
    }

    @ParameterizedTest(name = "{0} [{1}]")
    @MethodSource("空白だけの選択肢")
    @DisplayName("B14(D1): 作成・更新とも、空白だけの optionsJson は null として保存する")
    void 空白だけの選択肢はnullとして保存する(Scope scope, String blank) throws Exception {
        Long scopeId = newScope(scope);
        Map<String, Object> body = Map.of("name", "用紙", "fields", List.of(field("choice", FormFieldType.SELECT, blank)));
        Long existing = saveTemplate(scope, scopeId, "既存", FormStatus.DRAFT);
        saveField(existing, "old", FormFieldType.SELECT, "[\"旧\"]", 0);

        Reply created = create(scope, scopeId, body);

        assertThat(created.status()).as("作成の応答 %s", created.body()).isEqualTo(201);
        assertThat(storedOptions(created.body().at("/data/id").asLong())).containsExactly((String) null);

        Reply updated = update(scope, scopeId, existing, body);

        assertThat(updated.status()).as("更新の応答 %s", updated.body()).isEqualTo(200);
        assertThat(storedOptions(existing)).containsExactly((String) null);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B14(D2) 回帰ガード: 公開中でも、項目を送らない更新は既存の選択肢が不正でも通る")
    void 公開中でも項目を送らない更新は通る(Scope scope) throws Exception {
        Long scopeId = newScope(scope);
        Long template = saveTemplate(scope, scopeId, "用紙", FormStatus.PUBLISHED);
        saveField(template, "legacy", FormFieldType.SELECT, "[]", 0);

        Reply reply = update(scope, scopeId, template, Map.of("name", "変更後"));

        assertThat(reply.status()).as("応答 %s", reply.body()).isEqualTo(200);
        assertThat(storedOptions(template)).containsExactly("[]");
        assertThat(templateColumn(template, "name")).isEqualTo("変更後");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B14(D2) 回帰ガード: 公開中でも、正しい選択肢の項目を送る更新は通る")
    void 公開中でも正しい選択肢なら更新できる(Scope scope) throws Exception {
        Long scopeId = newScope(scope);
        Long template = saveTemplate(scope, scopeId, "用紙", FormStatus.PUBLISHED);
        saveField(template, "old", FormFieldType.SELECT, "[\"旧\"]", 0);

        Reply reply = update(scope, scopeId, template, Map.of("fields", List.of(
                field("choice", FormFieldType.SELECT, "[\"新\"]"), field("text", FormFieldType.TEXT, null))));

        assertThat(reply.status()).as("応答 %s", reply.body()).isEqualTo(200);
        assertThat(storedOptions(template)).containsExactly("[\"新\"]", null);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B14(D2) 回帰ガード: DRAFT の更新は空配列の選択肢でも通る")
    void 下書きの更新は空配列でも通る(Scope scope) throws Exception {
        Long scopeId = newScope(scope);
        Long template = saveTemplate(scope, scopeId, "用紙", FormStatus.DRAFT);
        saveField(template, "old", FormFieldType.SELECT, "[\"旧\"]", 0);

        Reply reply = update(scope, scopeId, template,
                Map.of("fields", List.of(field("choice", FormFieldType.SELECT, "[]"))));

        assertThat(reply.status()).as("応答 %s", reply.body()).isEqualTo(200);
        assertThat(storedOptions(template)).containsExactly("[]");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B11(D3): テンプレート一覧の不正な status は 500 でなく 400 COMMON_001")
    void テンプレート一覧の不正な状態は400(Scope scope) throws Exception {
        Long scopeId = newScope(scope);

        assertRejected(send(ADMIN, get(base(scope, scopeId)).param("status", "BOGUS")), 400, "COMMON_001");
    }

    static Stream<Arguments> 途中保存できる選択肢() {
        return Stream.of(Scope.values()).flatMap(scope ->
                Stream.concat(unpublishableOptions().values().stream(), Stream.of("[\"A\",\"B\"]"))
                        .map(options -> Arguments.of(scope, options)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("途中保存できる選択肢")
    @DisplayName("B14 回帰ガード: 公開できない選択肢でも、JSON として読めれば下書きの作成・更新はできる")
    void 下書きの途中保存は許す(Scope scope, String options) throws Exception {
        Long scopeId = newScope(scope);
        Map<String, Object> body = Map.of("name", "用紙", "fields", List.of(field("choice", FormFieldType.SELECT, options)));
        Long existing = saveTemplate(scope, scopeId, "既存", FormStatus.DRAFT);
        saveField(existing, "old", FormFieldType.SELECT, "[\"旧\"]", 0);

        Reply created = create(scope, scopeId, body);
        Reply updated = update(scope, scopeId, existing, body);

        assertThat(created.status()).as("作成の応答 %s", created.body()).isEqualTo(201);
        assertThat(updated.status()).as("更新の応答 %s", updated.body()).isEqualTo(200);
        JsonNode expected = options == null ? null : objectMapper.readTree(options);
        for (Long id : List.of(created.body().at("/data/id").asLong(), existing)) {
            List<String> stored = storedOptions(id);
            assertThat(stored).hasSize(1);
            assertThat(stored.get(0) == null ? null : objectMapper.readTree(stored.get(0))).isEqualTo(expected);
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"en", "zh", "ko", "es", "de"})
    @DisplayName("B14: FORM_023 の文言が ja 以外の5言語にもあり、日本語のままではない")
    void 新しいエラーの文言が各言語にある(String lang) throws Exception {
        String message = PropertiesLoaderUtils.loadProperties(new EncodedResource(
                new ClassPathResource("messages_" + lang + ".properties"), StandardCharsets.UTF_8))
                .getProperty("error.form.023");

        assertThat(message).as("messages_%s.properties の error.form.023", lang).isNotBlank();
        assertThat(message).doesNotContainPattern("[\\u3041-\\u30ff]");
    }

    // ═════════════ B15: 締切の解除 ═════════════

    private Long templateWithDeadline(Scope scope, Long scopeId) {
        return saveTemplate(scope, scopeId, "締切あり", FormStatus.DRAFT,
                b -> b.deadline(DEADLINE).description("説明").maxSubmissionsPerUser(3).targetCount(7));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B15: clearDeadline=true なら締切が null になり、他の項目は変わらない（AC-14）")
    void 締切を解除できる(Scope scope) throws Exception {
        Long scopeId = newScope(scope);
        Long template = templateWithDeadline(scope, scopeId);
        assertThat(templateColumn(template, "deadline")).as("前提: 締切がある").isNotNull();

        Reply reply = update(scope, scopeId, template, Map.of("clearDeadline", true));

        assertThat(reply.status()).as("応答 %s", reply.body()).isEqualTo(200);
        em.flush();
        assertThat(templateColumn(template, "deadline")).as("DB の締切").isNull();
        assertThat(reply.body().at("/data/timeline/deadline").isNull()).as("応答の締切").isTrue();
        assertThat(templateColumn(template, "name")).isEqualTo("締切あり");
        assertThat(templateColumn(template, "description")).isEqualTo("説明");
        assertThat(((Number) templateColumn(template, "max_submissions_per_user")).intValue()).isEqualTo(3);
        assertThat(((Number) templateColumn(template, "target_count")).intValue()).isEqualTo(7);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B15: clearDeadline=true と deadline の同時指定は 400 COMMON_001 で、締切も他の項目も変わらない")
    void 解除と新しい締切は同時に指定できない(Scope scope) throws Exception {
        Long scopeId = newScope(scope);
        Long template = templateWithDeadline(scope, scopeId);
        Object before = templateColumn(template, "deadline");

        Reply reply = update(scope, scopeId, template,
                Map.of("name", "変更後", "clearDeadline", true, "deadline", "2032-01-02T03:04:00Z"));

        assertRejected(reply, 400, "COMMON_001");
        assertThat(templateColumn(template, "deadline")).isEqualTo(before);
        assertThat(templateColumn(template, "name")).isEqualTo("締切あり");
    }

    static Stream<Arguments> 締切に触れない更新() {
        Map<String, Object> explicitNull = new LinkedHashMap<>();
        explicitNull.put("name", "変更後");
        explicitNull.put("deadline", null);
        explicitNull.put("clearDeadline", null);
        return Stream.of(Scope.values()).flatMap(scope -> Stream.of(
                Arguments.of(scope, Map.of("name", "変更後")),
                Arguments.of(scope, Map.of("name", "変更後", "clearDeadline", false)),
                Arguments.of(scope, explicitNull)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("締切に触れない更新")
    @DisplayName("B15 回帰ガード: clearDeadline が省略・false・null で deadline も無ければ締切は据え置き（AC-30）")
    void 触れなければ締切は据え置き(Scope scope, Map<String, Object> body) throws Exception {
        Long scopeId = newScope(scope);
        Long template = templateWithDeadline(scope, scopeId);
        Object before = templateColumn(template, "deadline");

        Reply reply = update(scope, scopeId, template, body);

        assertThat(reply.status()).as("応答 %s", reply.body()).isEqualTo(200);
        em.flush();
        assertThat(templateColumn(template, "name")).isEqualTo("変更後");
        assertThat(before).isNotNull();
        assertThat(templateColumn(template, "deadline")).isEqualTo(before);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B15 回帰ガード: clearDeadline=false と deadline の同時指定は新しい締切になる")
    void falseなら新しい締切を設定できる(Scope scope) throws Exception {
        Long scopeId = newScope(scope);
        Long template = templateWithDeadline(scope, scopeId);

        Reply reply = update(scope, scopeId, template,
                Map.of("clearDeadline", false, "deadline", "2032-01-02T03:04:00Z"));

        assertThat(reply.status()).as("応答 %s", reply.body()).isEqualTo(200);
        em.flush();
        em.clear();
        // DB の格納は UTC の壁時計
        assertThat(em.createNativeQuery("SELECT DATE_FORMAT(deadline, '%Y-%m-%d %H') FROM form_templates "
                + "WHERE id = :id").setParameter("id", template).getSingleResult()).isEqualTo("2032-01-02 03");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B15 回帰ガード: 締切が無いテンプレートに clearDeadline=true を送っても 200 で null のまま")
    void 締切が無くても解除は成功する(Scope scope) throws Exception {
        Long scopeId = newScope(scope);
        Long template = saveTemplate(scope, scopeId, "締切なし", FormStatus.DRAFT);

        assertThat(update(scope, scopeId, template, Map.of("clearDeadline", true)).status()).isEqualTo(200);
        assertThat(templateColumn(template, "deadline")).isNull();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B15 回帰ガード: 説明は空文字を送ると消え、省略なら据え置き（AC-14）")
    void 説明は空文字で消える(Scope scope) throws Exception {
        Long scopeId = newScope(scope);
        Long template = templateWithDeadline(scope, scopeId);

        assertThat(update(scope, scopeId, template, Map.of("name", "変更後")).status()).isEqualTo(200);
        em.flush();
        assertThat(templateColumn(template, "description")).isEqualTo("説明");

        assertThat(update(scope, scopeId, template, Map.of("description", "")).status()).isEqualTo(200);
        em.flush();
        assertThat(templateColumn(template, "description")).isEqualTo("");
    }

    // ═════════════ B16: 上限・目標数の下限 ═════════════

    private static final Map<String, String> COUNT_COLUMNS = Map.of(
            "maxSubmissionsPerUser", "max_submissions_per_user", "targetCount", "target_count");

    static Stream<Arguments> 件数の項目() {
        return Stream.of(Scope.values()).flatMap(scope ->
                Stream.of("maxSubmissionsPerUser", "targetCount").map(name -> Arguments.of(scope, name)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("件数の項目")
    @DisplayName("B16: 作成で上限・目標数が負なら 400 COMMON_001（fieldErrors に項目名）で、作られない（AC-13）")
    void 作成は負の値を拒否する(Scope scope, String name) throws Exception {
        Long scopeId = newScope(scope);

        Reply reply = create(scope, scopeId, Map.of("name", "用紙", name, -1));

        assertRejected(reply, 400, "COMMON_001");
        assertThat(reply.errorFields()).containsExactly(name);
        assertThat(((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM form_templates WHERE scope_type = :t AND scope_id = :s")
                .setParameter("t", scope.path).setParameter("s", scopeId).getSingleResult()).intValue()).isZero();
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("件数の項目")
    @DisplayName("B16: 更新で上限・目標数が負なら 400 COMMON_001（fieldErrors に項目名）で、値は変わらない（AC-13）")
    void 更新は負の値を拒否する(Scope scope, String name) throws Exception {
        Long scopeId = newScope(scope);
        Long template = templateWithDeadline(scope, scopeId);
        Object before = templateColumn(template, COUNT_COLUMNS.get(name));

        Reply reply = update(scope, scopeId, template, Map.of("name", "変更後", name, -1));

        assertRejected(reply, 400, "COMMON_001");
        assertThat(reply.errorFields()).containsExactly(name);
        assertThat(templateColumn(template, COUNT_COLUMNS.get(name))).isEqualTo(before);
        assertThat(templateColumn(template, "name")).isEqualTo("締切あり");
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("件数の項目")
    @DisplayName("B16 回帰ガード: 上限・目標数の 0 は作成・更新とも通り、更新では元の値を 0 に戻せる（AC-13）")
    void 零は許す(Scope scope, String name) throws Exception {
        Long scopeId = newScope(scope);
        Long existing = templateWithDeadline(scope, scopeId);

        Reply created = create(scope, scopeId, Map.of("name", "用紙", name, 0));
        Reply updated = update(scope, scopeId, existing, Map.of(name, 0));

        assertThat(created.status()).as("作成の応答 %s", created.body()).isEqualTo(201);
        assertThat(updated.status()).as("更新の応答 %s", updated.body()).isEqualTo(200);
        em.flush();
        for (Long id : List.of(created.body().at("/data/id").asLong(), existing)) {
            assertThat(((Number) templateColumn(id, COUNT_COLUMNS.get(name))).intValue()).isZero();
        }
    }

    // ═════════════ B17: 更新・削除の状態制限を足さない ═════════════

    static Stream<Arguments> テンプレートの状態() {
        return Stream.of(Scope.values()).flatMap(scope ->
                Stream.of(FormStatus.values()).map(status -> Arguments.of(scope, status)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("テンプレートの状態")
    @DisplayName("B17 回帰ガード: テンプレートの更新・削除は状態によらずできる（制限は別戦役 CMP-261226-0555）")
    void 更新と削除に状態制限を足さない(Scope scope, FormStatus status) throws Exception {
        Long scopeId = newScope(scope);
        Long template = saveTemplate(scope, scopeId, "用紙", status);

        assertThat(update(scope, scopeId, template, Map.of("name", "変更後")).status()).isEqualTo(200);
        em.flush();
        assertThat(templateColumn(template, "name")).isEqualTo("変更後");
        assertThat(templateColumn(template, "status")).isEqualTo(status.name());

        assertThat(send(ADMIN, delete(base(scope, scopeId) + "/" + template)).status()).isEqualTo(204);
        em.flush();
        assertThat(templateColumn(template, "deleted_at")).isNotNull();
    }

    // ═════════════ B13: テンプレート一覧の項目の一括取得 ═════════════

    static Stream<Arguments> テンプレート一覧() {
        return Stream.of(Scope.values()).flatMap(scope ->
                Stream.of(false, true).map(byStatus -> Arguments.of(scope, byStatus)));
    }

    private List<String> captureList(Scope scope, Long scopeId, boolean byStatus, int expectedRows) throws Exception {
        // 件数がページの大きさに届くと総件数の SQL が1本増えるため、20件でも届かない大きさで測る
        MockHttpServletRequestBuilder request = get(base(scope, scopeId)).param("size", "50");
        if (byStatus) {
            request.param("status", "PUBLISHED");
        }
        em.flush();
        em.clear();
        try (BoundSqlCapture.Window window = BoundSqlCapture.open()) {
            assertThat(sendOk(ADMIN, request).body().at("/data")).as("前提: 行数").hasSize(expectedRows);
            return window.statements();
        }
    }

    private void addTemplates(Scope scope, Long scopeId, int count) {
        for (int i = 0; i < count; i++) {
            Long id = saveTemplate(scope, scopeId, "用紙" + i, FormStatus.PUBLISHED);
            saveField(id, "second", FormFieldType.TEXT, null, 2);
            saveField(id, "first", FormFieldType.TEXT, null, 1);
        }
    }

    @ParameterizedTest(name = "{0} 状態指定={1}")
    @MethodSource("テンプレート一覧")
    @DisplayName("B13: テンプレート一覧の SQL の回数は1件でも20件でも同じ（AC-20）")
    void SQLの回数は件数によらない(Scope scope, boolean byStatus) throws Exception {
        Long scopeId = newScope(scope);
        addTemplates(scope, scopeId, 1);
        captureList(scope, scopeId, byStatus, 1); // キャッシュの有無で差が出ないように1回流す
        List<String> one = captureList(scope, scopeId, byStatus, 1);
        addTemplates(scope, scopeId, 19);

        List<String> twenty = captureList(scope, scopeId, byStatus, 20);

        assertThat(one).as("前提: SQL を捕捉できている").anyMatch(sql -> sql.contains("form_templates"));
        assertThat(twenty.size()).as("20件のときの SQL の回数（1件のとき %d 回）", one.size()).isEqualTo(one.size());
    }

    @ParameterizedTest(name = "{0} 状態指定={1}")
    @MethodSource("テンプレート一覧")
    @DisplayName("B13 回帰ガード: テンプレートが0件なら項目の取得をしない")
    void 零件なら項目を取得しない(Scope scope, boolean byStatus) throws Exception {
        List<String> none = captureList(scope, newScope(scope), byStatus, 0);

        assertThat(none).anyMatch(sql -> sql.contains("form_templates"));
        assertThat(none).noneMatch(sql -> sql.contains("form_template_fields"));
    }

    @ParameterizedTest(name = "{0} 状態指定={1}")
    @MethodSource("テンプレート一覧")
    @DisplayName("B13 回帰ガード: 各テンプレートの項目はそのテンプレートのものだけで sortOrder 順、項目なしは空配列")
    void 項目がテンプレートの間で混ざらない(Scope scope, boolean byStatus) throws Exception {
        Long scopeId = newScope(scope);
        addTemplates(scope, scopeId, 3);
        Long empty = saveTemplate(scope, scopeId, "項目なし", FormStatus.PUBLISHED);
        MockHttpServletRequestBuilder request = get(base(scope, scopeId));
        if (byStatus) {
            request.param("status", "PUBLISHED");
        }

        JsonNode data = sendOk(ADMIN, request).body().at("/data");

        assertThat(data).hasSize(4);
        for (JsonNode row : data) {
            assertThat(row.at("/audit/createdAt").asText()).isNotBlank();
            assertThat(row.get("fields").isArray()).isTrue();
            if (row.get("id").asLong() == empty) {
                assertThat(row.get("fields")).isEmpty();
            } else {
                assertThat(row.get("fields").findValuesAsText("fieldKey")).containsExactly("first", "second");
                assertThat(row.get("fields").findValuesAsText("templateId")).containsOnly(row.get("id").asText());
            }
        }
    }
}
