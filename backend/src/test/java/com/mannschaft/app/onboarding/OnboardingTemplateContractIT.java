package com.mannschaft.app.onboarding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261224-1538 試練: テンプレートとプリセットの API 契約（AC-1・AC-7）。
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("オンボーディング根治: テンプレート・プリセットの契約")
class OnboardingTemplateContractIT extends OnboardingItSupport {

    private static final String TEMPLATES = "/api/v1/onboarding/templates/";
    private static final String ADMIN_PRESETS = "/api/v1/admin/onboarding/presets";

    @ParameterizedTest
    @EnumSource(value = ScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-1 作成→並べ替えて編集→有効化。送った値がすべて残り、並びは sortOrder どおり")
    void AC1_作成編集並べ替え有効化(ScopeType type) throws Exception {
        Long scopeId = newScope(type, "AC1スコープ");
        Long admin = newAdmin(type, scopeId);
        ObjectNode body = full();
        Long id = createTemplate(admin, type, scopeId, body);

        ObjectNode reordered = body.deepCopy();
        JsonNode first = reordered.path("steps").get(0);
        JsonNode second = reordered.path("steps").get(1);
        ((ObjectNode) first).put("sortOrder", 1);
        ((ObjectNode) second).put("sortOrder", 0);
        assertThat(call(admin, HttpMethod.PUT, TEMPLATES + id, reordered).status()).isEqualTo(200);

        JsonNode saved = get(admin, TEMPLATES + id).data();
        assertThat(saved.path("description").asText()).isEqualTo("説明");
        assertThat(saved.path("welcomeMessage").asText()).isEqualTo("ようこそ");
        assertThat(saved.path("deadlineDays").asInt()).isEqualTo(14);
        assertThat(saved.path("reminderDaysBefore").asInt()).isEqualTo(2);
        assertThat(saved.path("steps").get(0).path("title").asText()).isEqualTo("規約");
        JsonNode form = saved.path("steps").get(1);
        assertThat(form.path("title").asText()).isEqualTo("申込書");
        assertThat(form.path("description").asText()).isEqualTo("提出する");
        assertThat(form.path("referenceId").asLong()).isEqualTo(77L);
        assertThat(form.path("deadlineOffsetDays").asInt()).isEqualTo(3);

        Res activated = post(admin, TEMPLATES + id + "/activate");
        assertThat(activated.status()).isEqualTo(200);
        assertThat(activated.data().path("status").asText()).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("AC-1 PUT は全置換: 期限・リマインドを null にすると未設定へ戻る")
    void AC1_期限を空に戻せる() throws Exception {
        Long team = newTeam("AC1期限");
        Long admin = newAdmin(ScopeType.TEAM, team);
        Long id = createTemplate(admin, ScopeType.TEAM, team, full());

        ObjectNode body = full();
        body.putNull("deadlineDays");
        body.putNull("reminderDaysBefore");
        assertThat(call(admin, HttpMethod.PUT, TEMPLATES + id, body).status()).isEqualTo(200);

        JsonNode saved = get(admin, TEMPLATES + id).data();
        assertThat(saved.path("deadlineDays").isNull()).as("期限: %s", saved).isTrue();
        assertThat(saved.path("reminderDaysBefore").isNull()).as("リマインド: %s", saved).isTrue();
    }

    @Test
    @DisplayName("AC-7 ステップ0件の有効化は 400 ONBOARDING_006 で、下書きのまま残る")
    void AC7_ステップ0件は有効化できない() throws Exception {
        Long team = newTeam("AC7空");
        Long admin = newAdmin(ScopeType.TEAM, team);
        Long id = createTemplate(admin, ScopeType.TEAM, team, template("空", false));

        Res res = post(admin, TEMPLATES + id + "/activate");
        assertThat(res.status()).isEqualTo(400);
        assertThat(res.code()).isEqualTo("ONBOARDING_006");
        assertThat(get(admin, TEMPLATES + id).data().path("status").asText()).isEqualTo("DRAFT");
    }

    @ParameterizedTest(name = "{0} 上限 {1}")
    @CsvSource({"name,100", "description,500", "welcomeMessage,1000",
            "step.title,100", "step.description,1000", "step.referenceUrl,500"})
    @DisplayName("AC-7 文字数: 上限ちょうどは 201、+1 は 400（作成・更新とも）")
    void AC7_文字数の上限(String field, int max) throws Exception {
        Long team = newTeam("AC7文字数");
        Long admin = newAdmin(ScopeType.TEAM, team);
        String path = scopePath(ScopeType.TEAM, team) + "/templates";

        Res ok = call(admin, HttpMethod.POST, path, with(field, "あ".repeat(max)));
        assertThat(ok.status()).as("ちょうど: %s", ok.body()).isEqualTo(201);
        assertThat(call(admin, HttpMethod.POST, path, with(field, "あ".repeat(max + 1))).status()).isEqualTo(400);
        String update = TEMPLATES + ok.data().path("id").asLong();
        assertThat(call(admin, HttpMethod.PUT, update, with(field, "あ".repeat(max))).status()).isEqualTo(200);
        assertThat(call(admin, HttpMethod.PUT, update, with(field, "あ".repeat(max + 1))).status()).isEqualTo(400);
    }

    @ParameterizedTest
    @ValueSource(strings = {"deadlineDays", "reminderDaysBefore", "step.deadlineOffsetDays"})
    @DisplayName("AC-7 日数: 0 と 365 は 201、-1 と 366 は 400")
    void AC7_日数の範囲(String field) throws Exception {
        Long team = newTeam("AC7日数");
        Long admin = newAdmin(ScopeType.TEAM, team);
        String path = scopePath(ScopeType.TEAM, team) + "/templates";
        for (int days : List.of(0, 365)) {
            assertThat(call(admin, HttpMethod.POST, path, withInt(field, days)).status()).as("%d", days).isEqualTo(201);
        }
        for (int days : List.of(-1, 366)) {
            assertThat(call(admin, HttpMethod.POST, path, withInt(field, days)).status()).as("%d", days).isEqualTo(400);
        }
    }

    @Test
    @DisplayName("AC-7 名前が上限ちょうどのテンプレートも複製できる（接尾辞込みで 100 文字に収まる）")
    void AC7_上限名の複製() throws Exception {
        Long team = newTeam("AC7複製");
        Long admin = newAdmin(ScopeType.TEAM, team);
        Long id = createTemplate(admin, ScopeType.TEAM, team, with("name", "名".repeat(100)));

        Res res = post(admin, TEMPLATES + id + "/duplicate");
        assertThat(res.status()).as("%s", res.body()).isEqualTo(201);
        assertThat(res.data().path("name").asText()).hasSizeLessThanOrEqualTo(100).endsWith("(コピー)");
    }

    @Test
    @DisplayName("AC-7 同時に有効化しても、有効なテンプレートはスコープに 1 つだけ")
    void AC7_同時有効化() throws Exception {
        Long team = newTeam("AC7同時有効化");
        Long admin = newAdmin(ScopeType.TEAM, team);
        for (int i = 0; i < 5; i++) {
            Long a = createTemplate(admin, ScopeType.TEAM, team, template("A" + i, false, step("s", "MANUAL")));
            Long b = createTemplate(admin, ScopeType.TEAM, team, template("B" + i, false, step("s", "MANUAL")));
            List<Res> results = together(() -> post(admin, TEMPLATES + a + "/activate"),
                    () -> post(admin, TEMPLATES + b + "/activate"));
            assertThat(results).allSatisfy(r -> assertThat(r.status()).as("%s", r.body()).isIn(200, 409));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM onboarding_templates WHERE scope_type = 'TEAM' "
                    + "AND scope_id = ? AND status = 'ACTIVE'", Integer.class, team)).isEqualTo(1);
        }
    }

    // ── プリセット ────────────────────────────────────────────────

    @Test
    @DisplayName("プリセットのカタログは steps を配列で返し、stepsJson を返さない。管理用は文字列のまま")
    void プリセットのカタログはstepsを配列で返す() throws Exception {
        Long sys = newSystemAdmin();
        Long viewer = newUser("閲覧", "者", "閲覧者", false);
        ObjectNode body = preset("[{\"title\":\"規約\",\"description\":\"読む\",\"stepType\":\"URL\","
                + "\"referenceUrl\":\"https://example.com\",\"deadlineOffsetDays\":5,\"sortOrder\":1},"
                + "{\"title\":\"挨拶\",\"stepType\":\"MANUAL\",\"sortOrder\":0}]");
        Res created = callAsSystemAdmin(sys, HttpMethod.POST, ADMIN_PRESETS, body);
        assertThat(created.status()).as("%s", created.body()).isEqualTo(201);
        long id = created.data().path("id").asLong();
        try {
            assertThat(created.data().path("stepsJson").isTextual()).isTrue();
            JsonNode found = null;
            for (JsonNode p : get(viewer, "/api/v1/onboarding/presets").data()) {
                if (p.path("id").asLong() == id) {
                    found = p;
                }
            }
            assertThat(found).isNotNull();
            assertThat(found.has("stepsJson")).isFalse();
            assertThat(found.path("steps").isArray()).as("%s", found).isTrue();
            assertThat(found.path("steps")).hasSize(2);
            assertThat(found.path("steps").get(0).path("title").asText()).isEqualTo("挨拶");
            assertThat(found.path("steps").get(0).path("description").isNull()).isTrue();
            JsonNode url = found.path("steps").get(1);
            assertThat(url.path("stepType").asText()).isEqualTo("URL");
            assertThat(url.path("referenceUrl").asText()).isEqualTo("https://example.com");
            assertThat(url.path("deadlineOffsetDays").asInt()).isEqualTo(5);
            assertThat(url.path("sortOrder").asInt()).isEqualTo(1);
        } finally {
            jdbc.update("DELETE FROM system_onboarding_presets WHERE id = ?", id);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "これはJSONではない", "[{\"stepType\":\"MANUAL\"}]",
            "[{\"title\":\"x\",\"stepType\":\"NOPE\"}]", "[null]", "null", ""})
    @DisplayName("管理用プリセット: ステップ配列として読めない stepsJson は作成・更新とも 400")
    void 読めないstepsJsonは400(String stepsJson) throws Exception {
        Long sys = newSystemAdmin();
        assertThat(callAsSystemAdmin(sys, HttpMethod.POST, ADMIN_PRESETS, preset(stepsJson)).status()).isEqualTo(400);

        Res ok = callAsSystemAdmin(sys, HttpMethod.POST, ADMIN_PRESETS, preset("[{\"title\":\"x\",\"stepType\":\"MANUAL\"}]"));
        assertThat(ok.status()).as("%s", ok.body()).isEqualTo(201);
        long id = ok.data().path("id").asLong();
        try {
            assertThat(callAsSystemAdmin(sys, HttpMethod.PUT, ADMIN_PRESETS + "/" + id, preset(stepsJson)).status())
                    .isEqualTo(400);
        } finally {
            jdbc.update("DELETE FROM system_onboarding_presets WHERE id = ?", id);
        }
    }

    @ParameterizedTest
    @CsvSource({"name,100", "description,500", "welcomeMessage,1000"})
    @DisplayName("管理用プリセットの文字数の上限も DB と同じ（+1 は 400）")
    void プリセットの文字数の上限(String field, int max) throws Exception {
        Long sys = newSystemAdmin();
        ObjectNode body = preset("[]").put(field, "あ".repeat(max + 1));
        assertThat(callAsSystemAdmin(sys, HttpMethod.POST, ADMIN_PRESETS, body).status()).isEqualTo(400);
    }

    @Test
    @DisplayName("プリセットから作成しても、空にして送った項目はプリセットの値に戻らない")
    void プリセット作成で空にした項目は戻らない() throws Exception {
        Long sys = newSystemAdmin();
        Long team = newTeam("プリセット空欄");
        Long admin = newAdmin(ScopeType.TEAM, team);
        ObjectNode source = preset("[{\"title\":\"x\",\"stepType\":\"MANUAL\"}]")
                .put("description", "プリセット説明").put("welcomeMessage", "プリセット挨拶")
                .put("isOrderEnforced", true).put("deadlineDays", 30);
        Res created = callAsSystemAdmin(sys, HttpMethod.POST, ADMIN_PRESETS, source);
        assertThat(created.status()).as("%s", created.body()).isEqualTo(201);
        long presetId = created.data().path("id").asLong();
        try {
            ObjectNode body = template("空にした", false, step("s", "MANUAL")).put("presetId", presetId);
            body.putNull("description");
            body.putNull("welcomeMessage");
            body.putNull("isOrderEnforced");
            body.putNull("deadlineDays");
            Long id = createTemplate(admin, ScopeType.TEAM, team, body);

            JsonNode saved = get(admin, TEMPLATES + id).data();
            assertThat(saved.path("description").isNull()).as("説明: %s", saved).isTrue();
            assertThat(saved.path("welcomeMessage").isNull()).as("挨拶: %s", saved).isTrue();
            assertThat(saved.path("deadlineDays").isNull()).as("期限: %s", saved).isTrue();
            assertThat(saved.path("isOrderEnforced").asBoolean()).as("順序強制: %s", saved).isFalse();
            assertThat(jdbc.queryForObject("SELECT preset_id FROM onboarding_templates WHERE id = ?",
                    Long.class, id)).isEqualTo(presetId);
        } finally {
            jdbc.update("DELETE FROM system_onboarding_presets WHERE id = ?", presetId);
        }
    }

    @Test
    @DisplayName("完了記録のあるアーカイブ済みを削除しても、ステップ行は残り、本人の進捗一覧は落ちない")
    void 削除してもステップ定義は残る() throws Exception {
        Long team = newTeam("削除");
        Long admin = newAdmin(ScopeType.TEAM, team);
        Long id = createActiveTemplate(admin, ScopeType.TEAM, team, template("削除対象", false, step("s", "MANUAL")));
        Long member = newUser("部", "員", "部員", false);
        insertMembership(member, ScopeType.TEAM, team, RoleKind.MEMBER);
        Long progress = insertProgress(id, member, ScopeType.TEAM, team, "IN_PROGRESS", 1, "2026-01-01 00:00:00");
        long stepId = jdbc.queryForObject("SELECT id FROM onboarding_template_steps WHERE template_id = ?",
                Long.class, id);
        Res done = completeStep(member, progress, stepId);
        assertThat(done.status()).as("完了: %s", done.body()).isEqualTo(200);
        assertThat(post(admin, TEMPLATES + id + "/archive").status()).isEqualTo(200);

        Res deleted = call(admin, HttpMethod.DELETE, TEMPLATES + id, null);
        assertThat(deleted.status()).as("削除: %s", deleted.body()).isEqualTo(204);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM onboarding_template_steps WHERE id = ?",
                Integer.class, stepId)).isEqualTo(1);
        Res mine = get(member, "/api/v1/onboarding/progresses/me");
        assertThat(mine.status()).as("%s", mine.body()).isEqualTo(200);
        assertThat(mine.data()).hasSize(1);
        assertThat(mine.data().get(0).path("templateName").isNull()).isTrue();
        assertThat(mine.data().get(0).path("steps")).isEmpty();
    }

    // ── 補助 ────────────────────────────────────────────────────

    private ObjectNode full() {
        ObjectNode body = template("テンプレート", true,
                step("申込書", "FORM").put("description", "提出する").put("referenceId", 77L).put("deadlineOffsetDays", 3),
                step("規約", "URL").put("referenceUrl", "https://example.com/rule"));
        return body.put("description", "説明").put("welcomeMessage", "ようこそ")
                .put("deadlineDays", 14).put("reminderDaysBefore", 2);
    }

    private ObjectNode with(String field, String value) {
        ObjectNode body = full();
        if (field.startsWith("step.")) {
            ((ObjectNode) body.path("steps").get(0)).put(field.substring(5), value);
        } else {
            body.put(field, value);
        }
        return body;
    }

    private ObjectNode withInt(String field, int value) {
        ObjectNode body = full();
        if (field.startsWith("step.")) {
            ((ObjectNode) body.path("steps").get(0)).put(field.substring(5), value);
        } else {
            body.put(field, value);
        }
        return body;
    }

    private ObjectNode preset(String stepsJson) {
        return json.createObjectNode().put("name", "試練プリセット").put("category", "OTHER").put("stepsJson", stepsJson);
    }

    interface Call {
        Res run() throws Exception;
    }

    /** 2 要求を同時に送る。 */
    static List<Res> together(Call a, Call b) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Res> fa = pool.submit(() -> {
                start.await();
                return a.run();
            });
            Future<Res> fb = pool.submit(() -> {
                start.await();
                return b.run();
            });
            start.countDown();
            return List.of(fa.get(), fb.get());
        }
    }
}
