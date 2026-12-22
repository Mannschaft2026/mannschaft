package com.mannschaft.app.supporter;

import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.support.test.scopecontent.AbstractSupporterScopeIT;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.MediaType;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261010-1127 BE 検分（中・低）で補完した結合試験（実 MySQL・MockMvc）。
 *
 * <ul>
 *   <li>AC-19/20: 受け入れ OFF の後も発行済みの SUPPORTER 招待は残り、承諾できる（自己登録の関所を当てない）。
 *       チームのメンバー限定では従来どおり 0159 の拒否（TEAM_073）。</li>
 *   <li>申請一覧の slug 解決（{@code ScopeSlugIdConverter} 経由）の HTTP 契約: 不存在・他スコープにだけある slug・
 *       数値文字列（他スコープの内部 ID・存在しない ID）・権限なし。</li>
 *   <li>AC-12: 通常の部外者と SYSTEM_ADMIN 単独の応答（ステータス・本文）が、内部詳細と PATCH の全経路で一致する。</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1127 検分の補完（招待・一覧の slug 契約・部外者と SYSTEM_ADMIN の一致・閉鎖後の再開）")
class SupporterScopeFollowUpContractIT extends AbstractSupporterScopeIT {

    private static final String NO_SUCH_SLUG = "c27-no-such-scope";

    @AfterEach
    void deleteInviteClaims() {
        jdbc.update("DELETE c FROM invite_token_claims c JOIN invite_tokens t ON t.id = c.token_id "
                + "WHERE t.team_id IN (?, ?) OR t.organization_id IN (?, ?)", fixture.teamId, fixture.otherTeamId,
                fixture.orgId, fixture.otherOrgId);
    }

    // ───────── AC-19 / 20 発行済みの SUPPORTER 招待 ─────────

    private String issueSupporterInvite(Scope scope) throws Exception {
        RoleSeedSupport.ensureCanonical(jdbc, "SUPPORTER");
        Long roleId = jdbc.queryForObject("SELECT id FROM roles WHERE name = 'SUPPORTER'", Long.class);
        Resp issued = perform(post("/api/v1/{path}/{slug}/invite-tokens", scope.path(), fixture.slug(scope))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleId\":" + roleId + ",\"expiresIn\":\"7d\",\"maxUses\":null}"), scope, Actor.ADMIN);
        assertThat(issued.status()).as("%s", issued).isEqualTo(201);
        return issued.data().path("token").asText();
    }

    private long liveSupporterInvites(Scope scope) {
        String column = scope == Scope.TEAM ? "team_id" : "organization_id";
        return jdbc.queryForObject("SELECT COUNT(*) FROM invite_tokens t JOIN roles r ON r.id = t.role_id "
                + "WHERE t." + column + " = ? AND r.name = 'SUPPORTER' AND t.revoked_at IS NULL", Long.class,
                fixture.scopeId(scope));
    }

    @ParameterizedTest
    @EnumSource(Scope.class)
    @DisplayName("AC-1127-19/20: OFF にしても発行済みの SUPPORTER 招待は残り、承諾すると SUPPORTER として入会する")
    void OFFでも発行済みの招待を承諾できる(Scope scope) throws Exception {
        String token = issueSupporterInvite(scope);
        long invitesBefore = liveSupporterInvites(scope);
        assertThat(invitesBefore).isEqualTo(1);

        Resp off = perform(patchJson(scope, fixture.slug(scope), body("supporterEnabled", false, "version",
                version(scope))), scope, Actor.ADMIN);
        assertThat(off.status()).as("%s", off).isEqualTo(200);
        assertThat(liveSupporterInvites(scope)).as("OFF は既存の招待に触れない").isEqualTo(invitesBefore);

        Long joiner = newUser();
        Resp join = performAs(post("/api/v1/invite/{token}/join", token), joiner);
        assertThat(join.status()).as("%s", join).isEqualTo(200);
        assertThat(jdbc.queryForList("SELECT role_kind FROM memberships WHERE user_id = ? AND scope_type = ? "
                + "AND scope_id = ? AND left_at IS NULL", String.class, joiner, scope.name(), fixture.scopeId(scope)))
                .containsExactly("SUPPORTER");
    }

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> restrictedButNotMembersOnly() {
        return java.util.stream.Stream.of(
                org.junit.jupiter.params.provider.Arguments.of(Scope.ORGANIZATION, "PRIVATE"),
                org.junit.jupiter.params.provider.Arguments.of(Scope.TEAM, "SUPPORTERS_AND_ABOVE"),
                org.junit.jupiter.params.provider.Arguments.of(Scope.TEAM, "GUESTS_AND_ABOVE"));
    }

    @ParameterizedTest(name = "{0} {1}")
    @org.junit.jupiter.params.provider.MethodSource("restrictedButNotMembersOnly")
    @DisplayName("AC-1127-14/19: SUPPORTER 招待を発行した後に PATCH で限定公開へ変えても招待は残り、0159 の拒否対象外なので承諾できる")
    void 限定公開へ変えても発行済みの招待を承諾できる(Scope scope, String restricted) throws Exception {
        String token = issueSupporterInvite(scope);
        assertThat(liveSupporterInvites(scope)).isEqualTo(1);

        Resp changed = perform(patchJson(scope, fixture.slug(scope), body("visibility", restricted, "version",
                version(scope))), scope, Actor.ADMIN);
        assertThat(changed.status()).as("%s", changed).isEqualTo(200);
        assertThat(visibility(scope)).isEqualTo(restricted);
        assertThat(liveSupporterInvites(scope)).as("限定公開への変更は既存の招待に触れない").isEqualTo(1);

        Long joiner = newUser();
        Resp join = performAs(post("/api/v1/invite/{token}/join", token), joiner);
        assertThat(join.status()).as("%s", join).isEqualTo(200);
        assertThat(jdbc.queryForList("SELECT role_kind FROM memberships WHERE user_id = ? AND scope_type = ? "
                + "AND scope_id = ? AND left_at IS NULL", String.class, joiner, scope.name(), fixture.scopeId(scope)))
                .containsExactly("SUPPORTER");
    }

    @Test
    @DisplayName("AC-1127-19: チームがメンバー限定なら、発行済みの SUPPORTER 招待の承諾は従来どおり 403 TEAM_073（在籍を作らない）")
    void メンバー限定では招待の承諾を拒否する() throws Exception {
        String token = issueSupporterInvite(Scope.TEAM);
        setColumn(Scope.TEAM, "visibility", "MEMBERS_AND_ABOVE");

        Long joiner = newUser();
        Resp join = performAs(post("/api/v1/invite/{token}/join", token), joiner);
        assertThat(join.status()).as("%s", join).isEqualTo(403);
        assertThat(join.code()).isEqualTo("TEAM_073");
        assertThat(activeMemberships(Scope.TEAM, joiner)).isZero();
    }

    // ───────── 申請一覧の slug 解決の HTTP 契約 ─────────

    private Resp listApplications(Scope scope, String slug, Actor actor) throws Exception {
        return perform(get("/api/v1/{path}/{slug}/supporter-applications", scope.path(), slug), scope, actor);
    }

    private static String otherScopeSlug(Scope scope, com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture f) {
        return scope == Scope.TEAM ? f.orgSlug : f.teamSlug;
    }

    @ParameterizedTest
    @EnumSource(Scope.class)
    @DisplayName("申請一覧: 不存在の slug と、もう一方のスコープにだけある slug は 404 COMMON_005（同じ本文）")
    void 不存在と他スコープのslugは404(Scope scope) throws Exception {
        Resp absent = listApplications(scope, NO_SUCH_SLUG, Actor.ADMIN);
        Resp other = listApplications(scope, otherScopeSlug(scope, fixture), Actor.ADMIN);
        assertThat(absent.status()).as("%s", absent).isEqualTo(404);
        assertThat(absent.code()).isEqualTo("COMMON_005");
        assertThat(other.status()).as("%s", other).isEqualTo(404);
        assertThat(other.code()).isEqualTo("COMMON_005");
        assertThat(other.json()).isEqualTo(absent.json());
    }

    @ParameterizedTest
    @EnumSource(Scope.class)
    @DisplayName("申請一覧: 数値文字列は内部 ID として解釈し、権限の無い実在 ID と存在しない ID はどちらも 403 COMMON_002（存在の有無を漏らさない）")
    void 数値文字列は内部IDとして扱い存在を漏らさない(Scope scope) throws Exception {
        Long otherId = scope == Scope.TEAM ? fixture.otherTeamId : fixture.otherOrgId;
        Resp existingOther = listApplications(scope, String.valueOf(otherId), Actor.ADMIN);
        Resp missing = listApplications(scope, "987654321987", Actor.ADMIN);
        assertThat(existingOther.status()).as("%s", existingOther).isEqualTo(403);
        assertThat(existingOther.code()).isEqualTo("COMMON_002");
        assertThat(missing.status()).as("%s", missing).isEqualTo(existingOther.status());
        assertThat(missing.json()).as("実在・不存在で同じ本文").isEqualTo(existingOther.json());

        Resp own = listApplications(scope, String.valueOf(fixture.scopeId(scope)), Actor.ADMIN);
        assertThat(own.status()).as("自スコープの内部 ID は 200: %s", own).isEqualTo(200);
    }

    @ParameterizedTest
    @EnumSource(Scope.class)
    @DisplayName("申請一覧: 実在するが管理権限の無い利用者（MEMBER・部外者・SYSTEM_ADMIN 単独）は 403 COMMON_002")
    void 権限なしは403(Scope scope) throws Exception {
        for (Actor actor : actors(Actor.MEMBER, Actor.OUTSIDER, Actor.SYSTEM_ADMIN)) {
            Resp resp = listApplications(scope, fixture.slug(scope), actor);
            assertThat(resp.status()).as("%s %s", actor, resp).isEqualTo(403);
            assertThat(resp.code()).as("%s", actor).isEqualTo("COMMON_002");
        }
    }

    // ───────── AC-12 部外者と SYSTEM_ADMIN 単独の本文一致 ─────────

    private Resp getDetail(Scope scope, String slug, Actor actor) throws Exception {
        return perform(get("/api/v1/{path}/{slug}", scope.path(), slug), scope, actor);
    }

    private Resp getPublicDetail(Scope scope, String slug, Actor actor) throws Exception {
        return perform(get("/api/v1/public/{path}/{slug}", scope.path(), slug), scope, actor);
    }

    private void assertSameResponse(String label, Resp outsider, Resp systemAdmin, int status) {
        assertThat(outsider.status()).as("%s 部外者 %s", label, outsider).isEqualTo(status);
        assertThat(systemAdmin.status()).as("%s SYSTEM_ADMIN %s", label, systemAdmin).isEqualTo(status);
        assertThat(systemAdmin.json()).as("%s 本文", label).isEqualTo(outsider.json());
    }

    @ParameterizedTest
    @EnumSource(Scope.class)
    @DisplayName("AC-1127-12: 限定公開・不存在・論理削除済みで、内部詳細と PATCH の応答（ステータス・本文）が部外者と SYSTEM_ADMIN 単独で一致する")
    void 部外者とSYSTEM_ADMINの本文が一致する(Scope scope) throws Exception {
        List<String> restricted = scope == Scope.TEAM
                ? List.of("GUESTS_AND_ABOVE", "SUPPORTERS_AND_ABOVE", "MEMBERS_AND_ABOVE") : List.of("PRIVATE");
        Map<String, Object> patchBody = body("supporterEnabled", false, "version", version(scope));
        for (String visibility : restricted) {
            setColumn(scope, "visibility", visibility);
            Resp detail = getDetail(scope, fixture.slug(scope), Actor.OUTSIDER);
            assertSameResponse(visibility + " 内部詳細", detail, getDetail(scope, fixture.slug(scope), Actor.SYSTEM_ADMIN),
                    403);
            assertThat(detail.code()).as(visibility).isEqualTo("VISIBILITY_001");
            assertSameResponse(visibility + " PATCH", perform(patchJson(scope, fixture.slug(scope), patchBody), scope,
                    Actor.OUTSIDER), perform(patchJson(scope, fixture.slug(scope), patchBody), scope, Actor.SYSTEM_ADMIN), 403);
        }
        setColumn(scope, "visibility", "PUBLIC");
        assertSameResponse("PUBLIC PATCH", perform(patchJson(scope, fixture.slug(scope), patchBody), scope,
                Actor.OUTSIDER), perform(patchJson(scope, fixture.slug(scope), patchBody), scope, Actor.SYSTEM_ADMIN), 403);

        String notFound = scope == Scope.TEAM ? "TEAM_001" : "ORG_001";
        Resp absentDetail = getDetail(scope, NO_SUCH_SLUG, Actor.OUTSIDER);
        assertSameResponse("不存在 内部詳細", absentDetail, getDetail(scope, NO_SUCH_SLUG, Actor.SYSTEM_ADMIN), 404);
        assertThat(absentDetail.code()).as("不存在 内部詳細").isEqualTo(notFound);
        Resp absentPublic = getPublicDetail(scope, NO_SUCH_SLUG, Actor.OUTSIDER);
        assertSameResponse("不存在 PATCH", perform(patchJson(scope, NO_SUCH_SLUG, patchBody), scope, Actor.OUTSIDER),
                perform(patchJson(scope, NO_SUCH_SLUG, patchBody), scope, Actor.SYSTEM_ADMIN), 404);

        jdbc.update("UPDATE " + table(scope) + " SET deleted_at = NOW() WHERE id = ?", fixture.scopeId(scope));
        Resp deleted = getDetail(scope, fixture.slug(scope), Actor.OUTSIDER);
        assertSameResponse("論理削除済み 内部詳細", deleted, getDetail(scope, fixture.slug(scope), Actor.SYSTEM_ADMIN), 404);
        assertThat(deleted.code()).isEqualTo(notFound);
        Resp deletedPublic = getPublicDetail(scope, fixture.slug(scope), Actor.OUTSIDER);
        assertSameResponse("論理削除済み 公開詳細", deletedPublic,
                getPublicDetail(scope, fixture.slug(scope), Actor.SYSTEM_ADMIN), 404);
        assertThat(deletedPublic.code()).as("論理削除済み 公開詳細").isEqualTo(scope == Scope.TEAM ? "TEAM_001" : "PUBLIC_001");
        assertThat(deletedPublic.json()).as("論理削除済みの公開詳細は不存在と同じ本文").isEqualTo(absentPublic.json());
        assertSameResponse("論理削除済み PATCH", perform(patchJson(scope, fixture.slug(scope), patchBody), scope,
                Actor.OUTSIDER), perform(patchJson(scope, fixture.slug(scope), patchBody), scope, Actor.SYSTEM_ADMIN), 404);
    }
}
