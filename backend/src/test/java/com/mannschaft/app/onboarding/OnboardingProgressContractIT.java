package com.mannschaft.app.onboarding;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpMethod;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * CMP-261224-1538 試練: 進捗の API 契約（AC-4・AC-5・AC-6・AC-7）。
 *
 * <p>{@code OnboardingMeController#list} の自己スコープ性（他人の進捗が一覧に出ない）もここで固定する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("オンボーディング根治: 進捗の契約")
class OnboardingProgressContractIT extends OnboardingItSupport {

    private static final String ME = "/api/v1/onboarding/progresses/me";
    private static final String PROGRESSES = "/api/v1/onboarding/progresses/";
    private static final String STARTED = "2026-12-01 00:00:00";

    @ParameterizedTest
    @EnumSource(value = ScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-4 自分の一覧にスコープ名・テンプレート名・ステップ名・完了可否が出て、順に完了すると COMPLETED になる")
    void AC4_自分の一覧とステップ完了(ScopeType type) throws Exception {
        Long scopeId = newScope(type, "青空クラブ" + type);
        Long admin = newAdmin(type, scopeId);
        Long member = newUser("山田", "花子", "はなこ", false);
        Long template = createActiveTemplate(admin, type, scopeId, template("入会手順", true,
                step("規約を読む", "URL").put("referenceUrl", "https://example.com"),
                step("資料を読む", "KNOWLEDGE_BASE"), step("申込書", "FORM"), step("挨拶", "MANUAL"))
                .put("welcomeMessage", "ようこそ"));
        Long progress = insertProgress(template, member, type, scopeId, "IN_PROGRESS", 4, STARTED);

        Res list = get(member, ME);
        assertThat(list.status()).isEqualTo(200);
        assertThat(list.data()).hasSize(1);
        JsonNode p = list.data().get(0);
        assertThat(p.path("scopeType").asText()).isEqualTo(type.name());
        assertThat(p.path("scopeId").asLong()).isEqualTo(scopeId);
        assertThat(p.path("scopeName").asText()).isEqualTo("青空クラブ" + type);
        assertThat(p.path("templateName").asText()).isEqualTo("入会手順");
        assertThat(p.path("welcomeMessage").asText()).isEqualTo("ようこそ");
        assertThat(p.path("steps")).hasSize(4);
        assertThat(p.has("completedAt")).isTrue();
        assertThat(p.path("completedAt").isNull()).isTrue();
        assertStep(p.path("steps").get(0), "規約を読む", false, true, false);
        assertStep(p.path("steps").get(1), "資料を読む", false, false, true);
        assertThat(get(member, ME + "/" + progress).data()).isEqualTo(p);
        assertThat(get(admin, PROGRESSES + progress).data()).isEqualTo(p);

        long second = p.path("steps").get(1).path("stepId").asLong();
        Res early = completeStep(member, progress, second);
        assertThat(early.status()).isEqualTo(409);
        assertThat(early.code()).isEqualTo("ONBOARDING_010");

        for (int i = 0; i < 4; i++) {
            JsonNode now = get(member, ME + "/" + progress).data();
            assertStep(now.path("steps").get(i), now.path("steps").get(i).path("title").asText(), false, true, false);
            Res done = completeStep(member, progress, now.path("steps").get(i).path("stepId").asLong());
            assertThat(done.status()).as("%d: %s", i, done.body()).isEqualTo(200);
            assertThat(done.data().path("completedSteps").asInt()).isEqualTo(i + 1);
        }
        JsonNode finished = get(member, ME + "?status=COMPLETED").data().get(0);
        assertThat(finished.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(finished.path("completionRate").asDouble()).isEqualTo(100.0);
        // 完了日時は実際の時刻を指し、オフセットは同じ応答の startedAt と揃う
        OffsetDateTime completedAt = OffsetDateTime.parse(finished.path("completedAt").asText());
        assertThat(completedAt.toInstant()).isCloseTo(Instant.now(), within(5, ChronoUnit.MINUTES));
        assertThat(completedAt.getOffset()).isEqualTo(OffsetDateTime.parse(finished.path("startedAt").asText()).getOffset());
        assertStep(finished.path("steps").get(3), "挨拶", true, false, false);
    }

    @Test
    @DisplayName("AC-4 順序を強制しなければ先のステップも完了でき、参照先つきの FORM/KNOWLEDGE_BASE とプロフィールは本人が完了できない")
    void AC4_本人が完了できない種別() throws Exception {
        Long team = newTeam("AC4種別");
        Long admin = newAdmin(ScopeType.TEAM, team);
        Long member = newUser("山田", "花子", "はなこ", false);
        Long template = createActiveTemplate(admin, ScopeType.TEAM, team, template("種別", false,
                step("プロフィール", "PROFILE_COMPLETION"), step("申込書", "FORM").put("referenceId", 5),
                step("資料", "KNOWLEDGE_BASE").put("referenceId", 6), step("挨拶", "MANUAL")));
        Long progress = insertProgress(template, member, ScopeType.TEAM, team, "IN_PROGRESS", 4, STARTED);

        JsonNode steps = get(member, ME + "/" + progress).data().path("steps");
        for (int i = 0; i < 3; i++) {
            assertThat(steps.get(i).path("canComplete").asBoolean(true)).as("%s", steps.get(i)).isFalse();
            assertThat(steps.get(i).path("isLocked").asBoolean(true)).isFalse();
            assertThat(completeStep(member, progress, steps.get(i).path("stepId").asLong()).code()).isEqualTo("ONBOARDING_011");
        }
        assertThat(steps.get(3).path("canComplete").asBoolean()).isTrue();
        assertThat(completeStep(member, progress, steps.get(3).path("stepId").asLong()).status()).isEqualTo(200);
        // 管理者は代理で完了できる
        assertThat(post(admin, PROGRESSES + progress + "/steps/" + steps.get(1).path("stepId").asLong() + "/complete")
                .data().path("completionType").asText()).isEqualTo("ADMIN_OVERRIDE");
    }

    @Test
    @DisplayName("AC-4 テンプレートが削除済みの進捗が混ざっても一覧は 200（削除済みはステップ空）。リセットは 404 のまま")
    void AC4_削除済みテンプレートが混ざっても一覧は出る() throws Exception {
        Long team = newTeam("AC4削除");
        Long admin = newAdmin(ScopeType.TEAM, team);
        Long member = newUser("山田", "花子", "はなこ", false);
        Long old = createActiveTemplate(admin, ScopeType.TEAM, team, template("旧", false, step("s", "MANUAL")));
        Long live = createActiveTemplate(admin, ScopeType.TEAM, team, template("新", false, step("s", "MANUAL")));
        Long oldProgress = insertProgress(old, member, ScopeType.TEAM, team, "SKIPPED", 1, "2026-11-01 00:00:00");
        insertProgress(live, member, ScopeType.TEAM, team, "IN_PROGRESS", 1, STARTED);
        assertThat(call(admin, HttpMethod.DELETE, "/api/v1/onboarding/templates/" + old, null).status()).isEqualTo(204);

        Res list = get(member, ME);
        assertThat(list.status()).as("%s", list.body()).isEqualTo(200);
        assertThat(list.data()).hasSize(2);
        assertThat(list.data().get(0).path("templateName").asText()).isEqualTo("新");
        assertThat(list.data().get(1).path("id").asLong()).isEqualTo(oldProgress);
        assertThat(list.data().get(1).path("steps").isArray()).isTrue();
        assertThat(list.data().get(1).path("steps")).isEmpty();
        assertThat(get(member, ME + "/" + oldProgress).status()).isEqualTo(200);
        assertThat(post(admin, PROGRESSES + oldProgress + "/reset").code()).isEqualTo("ONBOARDING_001");
    }

    @ParameterizedTest
    @EnumSource(value = ScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-5 管理者一覧: 実名、21人目以降、状態の絞り込みは全件、同じ開始時刻は id 降順、退会者の氏名は null")
    void AC5_管理者一覧(ScopeType type) throws Exception {
        Long scopeId = newScope(type, "AC5");
        Long admin = newAdmin(type, scopeId);
        Long template = createActiveTemplate(admin, type, scopeId, template("手順", false, step("s", "MANUAL")));
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            Long member = newUser("佐藤", "番号" + i, "ニックネーム" + i, false);
            ids.add(insertProgress(template, member, type, scopeId, i == 0 ? "SKIPPED" : "IN_PROGRESS", 1, STARTED));
        }
        jdbc.update("UPDATE users u JOIN onboarding_progresses p ON p.user_id = u.id SET u.deleted_at = NOW() WHERE p.id = ?",
                ids.get(1));

        Res page0 = get(admin, scopePath(type, scopeId) + "/progresses");
        Res page1 = get(admin, scopePath(type, scopeId) + "/progresses?page=1");
        assertThat(page0.data()).hasSize(20);
        assertThat(page1.data()).hasSize(5);
        assertThat(page0.body().path("meta").path("total").asInt()).isEqualTo(25);
        assertThat(page0.body().path("meta").path("totalPages").asInt()).isEqualTo(2);
        List<Long> seen = new ArrayList<>();
        page0.data().forEach(n -> seen.add(n.path("id").asLong()));
        page1.data().forEach(n -> seen.add(n.path("id").asLong()));
        assertThat(seen).containsExactlyElementsOf(ids.reversed());
        assertThat(page0.data().get(0).path("user").path("displayName").asText()).isEqualTo("佐藤 番号24");
        assertThat(page0.data().get(0).path("templateName").asText()).isEqualTo("手順");
        JsonNode withdrawn = page1.data().get(3).path("user");
        assertThat(withdrawn.path("id").isNumber()).isTrue();
        assertThat(withdrawn.path("displayName").isNull()).isTrue();

        // 並べ替えを明示しても同値の順序は安定する
        Res asc = get(admin, scopePath(type, scopeId) + "/progresses?sort=startedAt,asc&size=3");
        assertThat(asc.data().get(0).path("id").asLong()).isEqualTo(ids.get(24));

        // 1 ページ目に居ない SKIPPED も絞り込める
        Res skipped = get(admin, scopePath(type, scopeId) + "/progresses?status=SKIPPED");
        assertThat(skipped.data()).hasSize(1);
        assertThat(skipped.data().get(0).path("id").asLong()).isEqualTo(ids.get(0));
        assertThat(skipped.body().path("meta").path("total").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-5 管理者一覧のアバターは署名つきの表示 URL")
    void AC5_アバター() throws Exception {
        Long team = newTeam("AC5画像");
        Long admin = newAdmin(ScopeType.TEAM, team);
        Long template = createActiveTemplate(admin, ScopeType.TEAM, team, template("手順", false, step("s", "MANUAL")));
        Long member = newUser("佐藤", "次郎", "じろう", true);
        insertProgress(template, member, ScopeType.TEAM, team, "IN_PROGRESS", 1, STARTED);
        String url = get(admin, scopePath(ScopeType.TEAM, team) + "/progresses").data().get(0).path("user").path("avatarUrl").asText();
        assertThat(url).startsWith("http").contains("user/" + member + "/icon/");
    }

    @Test
    @DisplayName("AC-6 他人の進捗は一覧に出ず 404、別テンプレートのステップは本人・管理者とも 404 ONBOARDING_002")
    void AC6_他人と別テンプレート() throws Exception {
        Long team = newTeam("AC6");
        Long admin = newAdmin(ScopeType.TEAM, team);
        Long owner = newUser("本", "人", "本人", false);
        Long other = newUser("他", "人", "他人", false);
        Long foreign = createActiveTemplate(admin, ScopeType.TEAM, team, template("別", false, step("別の手順", "MANUAL")));
        Long mine = createActiveTemplate(admin, ScopeType.TEAM, team, template("自", false, step("手順", "MANUAL")));
        Long progress = insertProgress(mine, owner, ScopeType.TEAM, team, "IN_PROGRESS", 1, STARTED);
        long myStep = stepId(mine);
        long foreignStep = stepId(foreign);

        assertThat(get(other, ME).data()).isEmpty();
        assertThat(get(other, ME + "/" + progress).code()).isEqualTo("ONBOARDING_003");
        assertThat(get(other, ME + "/" + progress).status()).isEqualTo(404);
        assertThat(completeStep(other, progress, myStep).status()).isEqualTo(404);

        Res asMember = completeStep(owner, progress, foreignStep);
        assertThat(asMember.status()).as("%s", asMember.body()).isEqualTo(404);
        assertThat(asMember.code()).isEqualTo("ONBOARDING_002");
        Res asAdmin = post(admin, PROGRESSES + progress + "/steps/" + foreignStep + "/complete");
        assertThat(asAdmin.status()).isEqualTo(404);
        assertThat(asAdmin.code()).isEqualTo("ONBOARDING_002");
        assertThat(completedSteps(progress)).isZero();
    }

    @ParameterizedTest
    @EnumSource(value = ScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-6 一般メンバー・サポーター・部外者・SYSTEM_ADMIN は管理 API を使えない")
    void AC6_管理APIの認可(ScopeType type) throws Exception {
        Long scopeId = newScope(type, "AC6認可");
        Long admin = newAdmin(type, scopeId);
        Long owner = newUser("本", "人", "本人", false);
        insertMembership(owner, type, scopeId, RoleKind.MEMBER);
        Long supporter = newUser("応", "援", "応援", false);
        insertMembership(supporter, type, scopeId, RoleKind.SUPPORTER);
        Long template = createActiveTemplate(admin, type, scopeId, template("手順", false, step("s", "MANUAL")));
        Long progress = insertProgress(template, owner, type, scopeId, "IN_PROGRESS", 1, STARTED);
        Map<String, Long> denied = new LinkedHashMap<>();
        denied.put("MEMBER（本人）", owner);
        denied.put("SUPPORTER", supporter);
        denied.put("OUTSIDER", newUser("部", "外", "部外", false));
        denied.put("SYSTEM_ADMIN", newSystemAdmin());

        String scope = scopePath(type, scopeId);
        JsonNode body = template("x", false);
        for (Map.Entry<String, Long> who : denied.entrySet()) {
            for (Object[] api : new Object[][]{
                    {HttpMethod.GET, scope + "/templates", null}, {HttpMethod.POST, scope + "/templates", body},
                    {HttpMethod.GET, scope + "/progresses", null}, {HttpMethod.POST, scope + "/remind", null},
                    {HttpMethod.GET, "/api/v1/onboarding/templates/" + template, null},
                    {HttpMethod.PUT, "/api/v1/onboarding/templates/" + template, body},
                    {HttpMethod.POST, "/api/v1/onboarding/templates/" + template + "/activate", null},
                    {HttpMethod.POST, "/api/v1/onboarding/templates/" + template + "/archive", null},
                    {HttpMethod.POST, "/api/v1/onboarding/templates/" + template + "/duplicate", null},
                    {HttpMethod.DELETE, "/api/v1/onboarding/templates/" + template, null},
                    {HttpMethod.GET, PROGRESSES + progress, null}, {HttpMethod.POST, PROGRESSES + progress + "/skip", null},
                    {HttpMethod.POST, PROGRESSES + progress + "/reset", null},
                    {HttpMethod.POST, PROGRESSES + progress + "/steps/" + stepId(template) + "/complete", null}}) {
                HttpMethod method = (HttpMethod) api[0];
                Res res = who.getKey().equals("SYSTEM_ADMIN")
                        ? callAsSystemAdmin(who.getValue(), method, (String) api[1], (JsonNode) api[2])
                        : call(who.getValue(), method, (String) api[1], (JsonNode) api[2]);
                assertThat(res.status()).as("%s %s %s: %s", who.getKey(), method, api[1], res.body()).isEqualTo(403);
            }
        }
        assertThat(completedSteps(progress)).isZero();
        assertThat(get(null, ME).status()).isEqualTo(401);
    }

    @Test
    @DisplayName("AC-7 同じステップの同時完了は 200 と 409 ONBOARDING_009 で、完了数は 1 だけ増える（最後のステップでも同じ）")
    void AC7_同時完了() throws Exception {
        Long team = newTeam("AC7同時");
        Long admin = newAdmin(ScopeType.TEAM, team);
        for (int steps = 1; steps <= 2; steps++) {
            Long template = createActiveTemplate(admin, ScopeType.TEAM, team, steps == 1
                    ? template("1", false, step("a", "MANUAL"))
                    : template("2", false, step("a", "MANUAL"), step("b", "MANUAL")));
            long step = stepId(template);
            for (int round = 0; round < 8; round++) {
                Long member = newUser("連", "打", "連打", false);
                Long progress = insertProgress(template, member, ScopeType.TEAM, team, "IN_PROGRESS", steps, STARTED);
                List<Res> results = OnboardingTemplateContractIT.together(
                        () -> completeStep(member, progress, step), () -> completeStep(member, progress, step));
                assertThat(results).extracting(Res::status).containsExactlyInAnyOrder(200, 409);
                assertThat(results).filteredOn(r -> r.status() == 409)
                        .allSatisfy(r -> assertThat(r.code()).isEqualTo("ONBOARDING_009"));
                assertThat(completedSteps(progress)).isEqualTo(1);
            }
        }
    }

    @Test
    @DisplayName("AC-7 別々のステップの同時完了でも完了数を取りこぼさず COMPLETED になる")
    void AC7_別ステップの同時完了() throws Exception {
        Long team = newTeam("AC7別");
        Long admin = newAdmin(ScopeType.TEAM, team);
        Long template = createActiveTemplate(admin, ScopeType.TEAM, team,
                template("2", false, step("a", "MANUAL"), step("b", "MANUAL")));
        List<Long> steps = jdbc.queryForList("SELECT id FROM onboarding_template_steps WHERE template_id = ? ORDER BY sort_order",
                Long.class, template);
        for (int round = 0; round < 8; round++) {
            Long member = newUser("連", "打", "連打", false);
            Long progress = insertProgress(template, member, ScopeType.TEAM, team, "IN_PROGRESS", 2, STARTED);
            List<Res> results = OnboardingTemplateContractIT.together(
                    () -> completeStep(member, progress, steps.get(0)), () -> completeStep(member, progress, steps.get(1)));
            assertThat(results).extracting(Res::status).containsExactly(200, 200);
            assertThat(completedSteps(progress)).isEqualTo(2);
            assertThat(get(member, ME + "/" + progress).data().path("status").asText()).isEqualTo("COMPLETED");
        }
    }

    @Test
    @DisplayName("AC-7 進捗が 0 件なら自分の一覧も管理者一覧も空配列の 200")
    void AC7_0件() throws Exception {
        Long team = newTeam("AC7ゼロ");
        Long admin = newAdmin(ScopeType.TEAM, team);
        assertThat(get(admin, ME).data().isArray()).isTrue();
        assertThat(get(admin, ME).data()).isEmpty();
        Res list = get(admin, scopePath(ScopeType.TEAM, team) + "/progresses");
        assertThat(list.status()).isEqualTo(200);
        assertThat(list.data()).isEmpty();
        assertThat(get(admin, scopePath(ScopeType.TEAM, team) + "/templates").data()).isEmpty();
    }

    private void assertStep(JsonNode step, String title, boolean completed, boolean canComplete, boolean locked) {
        assertThat(step.path("title").asText()).isEqualTo(title);
        assertThat(step.path("isCompleted").asBoolean()).as("isCompleted %s", step).isEqualTo(completed);
        assertThat(step.path("canComplete").isBoolean()).as("canComplete がある %s", step).isTrue();
        assertThat(step.path("isLocked").isBoolean()).as("isLocked がある %s", step).isTrue();
        assertThat(step.path("canComplete").asBoolean()).as("canComplete %s", step).isEqualTo(canComplete);
        assertThat(step.path("isLocked").asBoolean()).as("isLocked %s", step).isEqualTo(locked);
    }

    private long stepId(Long templateId) {
        return jdbc.queryForObject("SELECT id FROM onboarding_template_steps WHERE template_id = ? ORDER BY sort_order LIMIT 1",
                Long.class, templateId);
    }

    private int completedSteps(Long progressId) {
        return jdbc.queryForObject("SELECT completed_steps FROM onboarding_progresses WHERE id = ?", Integer.class, progressId);
    }
}
