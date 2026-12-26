package com.mannschaft.app.onboarding;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mannschaft.app.membership.dto.MembershipCreateRequest;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.service.MembershipService;
import com.mannschaft.app.organization.event.OrganizationMemberAuditEvent;
import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;
import com.mannschaft.app.team.event.TeamMemberAuditEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261224-1538 試練: 加入からの自動開始とプロフィール完了（AC-2・AC-3・AC-9）。
 *
 * <p>入会は本番の合流点 {@code MembershipService#join} を実コミットし、AFTER_COMMIT のリスナーまで通す。
 * プロフィールの更新は本番の HTTP API（{@code PUT /users/me}・{@code PUT /users/me/profile-media/icon}）で行う。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("オンボーディング根治: 自動開始とプロフィール完了")
class OnboardingAutoStartIT extends OnboardingItSupport {

    private static final String ME = "/api/v1/onboarding/progresses/me";

    @Autowired private MembershipService membershipService;
    @Autowired private PlatformAccountAffiliationPolicy affiliationPolicy;
    @Autowired private ApplicationEventPublisher events;

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void captureLogs() {
        logs.start();
        ((Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        ((Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).detachAppender(logs);
    }

    // ── AC-3 ────────────────────────────────────────────────────

    @ParameterizedTest
    @EnumSource(value = ScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-3 加入で進捗が 1 件でき、重複イベント・退会後の再加入でも 1 件のまま")
    void AC3_加入で1件(ScopeType type) throws Exception {
        Long scopeId = newScope(type, "AC3");
        Long admin = newAdmin(type, scopeId);
        createActiveTemplate(admin, type, scopeId, template("手順", false, step("s", "MANUAL")).put("deadlineDays", 7));
        Long member = newUser("加", "入", "加入", false);

        join(member, type, scopeId, RoleKind.MEMBER);
        awaitEventPoolIdle();
        assertThat(progressCount(member)).isEqualTo(1);
        JsonNode progress = get(member, ME).data().get(0);
        assertThat(progress.path("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(progress.path("totalSteps").asInt()).isEqualTo(1);
        assertThat(progress.path("deadlineAt").isTextual()).isTrue();

        publishJoined(member, type, scopeId);
        awaitEventPoolIdle();
        jdbc.update("UPDATE memberships SET left_at = NOW() WHERE user_id = ?", member);
        join(member, type, scopeId, RoleKind.MEMBER);
        awaitEventPoolIdle();
        assertThat(progressCount(member)).isEqualTo(1);
        assertNoErrors();
    }

    @ParameterizedTest
    @EnumSource(value = ScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-3 重複イベントが同時に届いても 1 件で、エラーにもならない")
    void AC3_同時の重複イベント(ScopeType type) throws Exception {
        Long scopeId = newScope(type, "AC3同時");
        Long admin = newAdmin(type, scopeId);
        createActiveTemplate(admin, type, scopeId, template("手順", false, step("s", "MANUAL")));
        for (int i = 0; i < 10; i++) {
            Long member = newUser("加", "入", "加入", false);
            insertMembership(member, type, scopeId, RoleKind.MEMBER);
            tx.executeWithoutResult(t -> {
                publishJoinedInTx(member, type, scopeId);
                publishJoinedInTx(member, type, scopeId);
            });
            awaitEventPoolIdle();
            assertThat(progressCount(member)).isEqualTo(1);
        }
        assertNoErrors();
    }

    @ParameterizedTest
    @EnumSource(value = ScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-3 サポーターは 0 件（招待の監査が JOINED を出す経路でも）、有効なテンプレートなしは 0 件でエラーなし")
    void AC3_対象外(ScopeType type) throws Exception {
        Long scopeId = newScope(type, "AC3対象外");
        Long admin = newAdmin(type, scopeId);
        Long early = newUser("早", "い", "早い", false);
        createTemplate(admin, type, scopeId, template("下書き", false, step("s", "MANUAL")));
        join(early, type, scopeId, RoleKind.MEMBER);
        awaitEventPoolIdle();
        assertThat(progressCount(early)).isZero();

        createActiveTemplate(admin, type, scopeId, template("手順", false, step("s", "MANUAL")));
        Long supporter = newUser("応", "援", "応援", false);
        join(supporter, type, scopeId, RoleKind.SUPPORTER);
        publishJoined(supporter, type, scopeId);
        awaitEventPoolIdle();
        assertThat(progressCount(supporter)).isZero();
        assertNoErrors();

        // 対照: 同じスコープで正式メンバーは始まる
        Long member = newUser("正", "式", "正式", false);
        join(member, type, scopeId, RoleKind.MEMBER);
        awaitEventPoolIdle();
        assertThat(progressCount(member)).isEqualTo(1);
    }

    // ── AC-2 ────────────────────────────────────────────────────

    @Test
    @DisplayName("AC-2 標準プリセット 5 種（V11.125 の実データ）すべてから作成し、加入したメンバーが最後まで完了して COMPLETED になる")
    void AC2_標準プリセットを最後まで() throws Exception {
        jdbc.update("DELETE FROM system_onboarding_presets");
        ResourceDatabasePopulator seed = new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V11.125__seed_system_onboarding_presets.sql"));
        seed.setSqlScriptEncoding(StandardCharsets.UTF_8.name());
        seed.execute(jdbc.getDataSource());
        try {
            Long team = newTeam("AC2");
            Long admin = newAdmin(ScopeType.TEAM, team);
            JsonNode presets = get(admin, "/api/v1/onboarding/presets").data();
            assertThat(presets).hasSize(5);
            for (JsonNode preset : presets) {
                assertThat(preset.path("steps").size()).as("%s", preset).isGreaterThanOrEqualTo(4);
                ObjectNode body = json.createObjectNode();
                for (String field : List.of("name", "description", "welcomeMessage", "isOrderEnforced", "deadlineDays")) {
                    body.set(field, preset.get(field));
                }
                body.set("presetId", preset.get("id"));
                body.set("steps", (ArrayNode) preset.path("steps"));
                createActiveTemplate(admin, ScopeType.TEAM, team, body);

                Long member = newUser("新", "人", "新人", true);
                join(member, ScopeType.TEAM, team, RoleKind.MEMBER);
                awaitEventPoolIdle();
                JsonNode progress = get(member, ME).data().get(0);
                assertThat(progress.path("steps").get(0).path("completionType").asText())
                        .as("先頭のプロフィールは自動完了: %s", progress).isEqualTo("AUTO_PROFILE");
                for (int i = 1; i < progress.path("steps").size(); i++) {
                    Res done = completeStep(member, progress.path("id").asLong(),
                            progress.path("steps").get(i).path("stepId").asLong());
                    assertThat(done.status()).as("%s の %d 番目: %s", preset.path("name"), i, done.body()).isEqualTo(200);
                }
                assertThat(get(member, ME).data().get(0).path("status").asText()).isEqualTo("COMPLETED");
            }
        } finally {
            jdbc.update("DELETE FROM system_onboarding_presets");
        }
    }

    // ── AC-9 ────────────────────────────────────────────────────

    @Test
    @DisplayName("AC-9 画像が無いと始めても完了せず、画像の登録がコミットされると全スコープの進捗で完了する")
    void AC9_画像の登録で完了() throws Exception {
        Long team = newTeam("AC9チーム");
        Long org = newOrg("AC9組織");
        createActiveTemplate(newAdmin(ScopeType.TEAM, team), ScopeType.TEAM, team, profileFirst());
        createActiveTemplate(newAdmin(ScopeType.ORGANIZATION, org), ScopeType.ORGANIZATION, org, profileFirst());
        Long member = newUser("画", "像", "画像なし", false);
        join(member, ScopeType.TEAM, team, RoleKind.MEMBER);
        join(member, ScopeType.ORGANIZATION, org, RoleKind.MEMBER);
        awaitEventPoolIdle();
        assertThat(get(member, ME).data()).hasSize(2)
                .allSatisfy(p -> assertThat(p.path("completedSteps").asInt()).isZero());

        // 表示名だけの更新では完了しない
        assertThat(call(member, HttpMethod.PUT, "/api/v1/users/me", json.createObjectNode().put("nickname", "新しい名前"))
                .status()).isEqualTo(200);
        awaitEventPoolIdle();
        assertThat(get(member, ME).data()).allSatisfy(p -> assertThat(p.path("completedSteps").asInt()).isZero());

        Res icon = call(member, HttpMethod.PUT, "/api/v1/users/me/profile-media/icon",
                json.createObjectNode().put("r2Key", avatarKey(member)));
        assertThat(icon.status()).as("%s", icon.body()).isEqualTo(200);
        awaitEventPoolIdle();
        assertThat(get(member, ME).data()).hasSize(2).allSatisfy(p -> {
            assertThat(p.path("completedSteps").asInt()).isEqualTo(1);
            assertThat(p.path("steps").get(0).path("completionType").asText()).isEqualTo("AUTO_PROFILE");
        });
        assertNoErrors();
    }

    @Test
    @DisplayName("AC-9 表示名の更新がコミットされたときも完了する")
    void AC9_表示名の更新で完了() throws Exception {
        Long team = newTeam("AC9表示名");
        createActiveTemplate(newAdmin(ScopeType.TEAM, team), ScopeType.TEAM, team, profileFirst());
        Long member = newUser("表", "示", " ", true);
        join(member, ScopeType.TEAM, team, RoleKind.MEMBER);
        awaitEventPoolIdle();
        assertThat(get(member, ME).data().get(0).path("completedSteps").asInt()).isZero();

        assertThat(call(member, HttpMethod.PUT, "/api/v1/users/me", json.createObjectNode().put("nickname", "名前")).status())
                .isEqualTo(200);
        awaitEventPoolIdle();
        assertThat(get(member, ME).data().get(0).path("completedSteps").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-9 開始直後・前のステップの完了直後・リセット直後に完了し、順序強制で前が未完了なら完了しない")
    void AC9_開始と解放とリセット() throws Exception {
        Long team = newTeam("AC9機会");
        Long admin = newAdmin(ScopeType.TEAM, team);
        createActiveTemplate(admin, ScopeType.TEAM, team, template("順", true, step("規約", "MANUAL"),
                step("プロフィール", "PROFILE_COMPLETION"), step("挨拶", "MANUAL")));
        Long member = newUser("順", "番", "順番", true);
        join(member, ScopeType.TEAM, team, RoleKind.MEMBER);
        awaitEventPoolIdle();
        JsonNode p = get(member, ME).data().get(0);
        long id = p.path("id").asLong();
        assertThat(p.path("completedSteps").asInt()).as("前が未完了").isZero();

        // 更新イベントが来ても、前が未完了なら完了しない
        assertThat(call(member, HttpMethod.PUT, "/api/v1/users/me", json.createObjectNode().put("nickname", "順番2")).status())
                .isEqualTo(200);
        awaitEventPoolIdle();
        assertThat(get(member, ME).data().get(0).path("completedSteps").asInt()).isZero();

        Res done = completeStep(member, id, p.path("steps").get(0).path("stepId").asLong());
        assertThat(done.data().path("completedSteps").asInt()).as("解放された分も応答に入る: %s", done.body()).isEqualTo(2);
        assertThat(get(member, ME).data().get(0).path("steps").get(1).path("completionType").asText()).isEqualTo("AUTO_PROFILE");
        Res last = completeStep(member, id, p.path("steps").get(2).path("stepId").asLong());
        assertThat(last.data().path("progressStatus").asText()).isEqualTo("COMPLETED");

        // 先頭がプロフィールのテンプレート: 開始直後とリセット直後
        createActiveTemplate(admin, ScopeType.TEAM, team, profileFirst());
        Long second = newUser("二", "人", "二人", true);
        join(second, ScopeType.TEAM, team, RoleKind.MEMBER);
        awaitEventPoolIdle();
        JsonNode q = get(second, ME).data().get(0);
        assertThat(q.path("completedSteps").asInt()).as("開始直後").isEqualTo(1);
        completeStep(second, q.path("id").asLong(), q.path("steps").get(1).path("stepId").asLong());
        assertThat(get(second, ME).data().get(0).path("status").asText()).isEqualTo("COMPLETED");
        Res reset = post(admin, "/api/v1/onboarding/progresses/" + q.path("id").asLong() + "/reset");
        assertThat(reset.status()).as("%s", reset.body()).isEqualTo(200);
        assertThat(reset.data().path("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(reset.data().path("completedSteps").asInt()).as("リセット直後").isEqualTo(1);
        assertThat(get(second, ME).data().get(0).path("completedSteps").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-9 解放されたプロフィールが最後のステップなら、その場で COMPLETED になる")
    void AC9_最後がプロフィール() throws Exception {
        Long team = newTeam("AC9最後");
        createActiveTemplate(newAdmin(ScopeType.TEAM, team), ScopeType.TEAM, team,
                template("末尾", true, step("規約", "MANUAL"), step("プロフィール", "PROFILE_COMPLETION")));
        Long member = newUser("最", "後", "最後", true);
        join(member, ScopeType.TEAM, team, RoleKind.MEMBER);
        awaitEventPoolIdle();
        JsonNode p = get(member, ME).data().get(0);
        Res done = completeStep(member, p.path("id").asLong(), p.path("steps").get(0).path("stepId").asLong());
        assertThat(done.data().path("progressStatus").asText()).as("%s", done.body()).isEqualTo("COMPLETED");
        assertThat(done.data().path("completionRate").asDouble()).isEqualTo(100.0);
    }

    // ── 補助 ────────────────────────────────────────────────────

    private ObjectNode profileFirst() {
        return template("プロフィールから", true, step("プロフィール", "PROFILE_COMPLETION"), step("挨拶", "MANUAL"));
    }

    private void join(Long userId, ScopeType type, Long scopeId, RoleKind kind) {
        MembershipCreateRequest req = new MembershipCreateRequest();
        req.setUserId(userId);
        req.setScopeType(type);
        req.setScopeId(scopeId);
        req.setRoleKind(kind);
        req.setSource("ADMIN_DIRECT");
        PlatformAccountAffiliationPolicy.runJudged(affiliationPolicy.judge(List.of(userId)),
                () -> membershipService.join(req));
    }

    private void publishJoined(Long userId, ScopeType type, Long scopeId) {
        tx.executeWithoutResult(t -> publishJoinedInTx(userId, type, scopeId));
    }

    private void publishJoinedInTx(Long userId, ScopeType type, Long scopeId) {
        events.publishEvent(type == ScopeType.TEAM
                ? new TeamMemberAuditEvent(userId, userId, scopeId, TeamMemberAuditEvent.SubType.JOINED)
                : new OrganizationMemberAuditEvent(userId, userId, scopeId, OrganizationMemberAuditEvent.SubType.JOINED));
    }

    /** 想定内の「何もしない」が、失敗のログ（オンボーディングの WARN 以上・非同期の未捕捉例外）として残らないこと。 */
    private void assertNoErrors() {
        assertThat(List.copyOf(logs.list)).filteredOn(e ->
                        (e.getLoggerName().startsWith("com.mannschaft.app.onboarding") && e.getLevel().isGreaterOrEqual(Level.WARN))
                                || e.getLoggerName().contains("AsyncUncaughtExceptionHandler"))
                .extracting(ILoggingEvent::getFormattedMessage).isEmpty();
    }
}
