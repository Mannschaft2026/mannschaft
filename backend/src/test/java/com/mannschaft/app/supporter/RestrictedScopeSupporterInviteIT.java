package com.mannschaft.app.supporter;

import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.MediaType;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261010-1128: 招待と限定公開のサポーター申請の交差（実 MySQL・MockMvc。AC-1128-13b・20・26・27・28）。
 *
 * <ul>
 *   <li>招待プレビューの {@code targetSlug}: 既存の {@code valid} と同じ 1 回の判定結果が true のときだけ招待先の slug、
 *       false なら null。トークン不在は従来どおり 404 {@code ROLE_002}。</li>
 *   <li>D1 修正版: SUPPORTER 在籍と PENDING が併存する人の承認は在籍を増やさず 204 で申請を APPROVED にする。
 *       MEMBER など正規所属との併存は 409 {@code MEMBERSHIP_ACTIVE_EXISTS}。</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1128 招待と限定公開の申請（targetSlug・招待の回帰・D1 の交差）")
class RestrictedScopeSupporterInviteIT extends RestrictedSupporterItSupport {

    // ───────── AC-20 ─────────

    private JsonNode preview(String token) throws Exception {
        Resp resp = previewInvite(token, newUser());
        assertThat(resp.status()).as("プレビュー %s", resp).isEqualTo(200);
        return resp.data();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-20: 有効な招待のプレビューは 200・valid=true・targetSlug が招待先の slug")
    void 有効な招待はtargetSlug(Scope scope) throws Exception {
        String token = issueInvite(scope, "SUPPORTER");
        JsonNode data = preview(token);
        assertThat(data.path("valid").asBoolean()).isTrue();
        assertThat(data.has("targetSlug")).as("応答に targetSlug がある: %s", data).isTrue();
        assertThat(data.path("targetSlug").asText(null)).isEqualTo(fixture.slug(scope));
    }

    @Test
    @DisplayName("AC-1128-20: トークン不在は従来どおり 404 ROLE_002")
    void 不在は404() throws Exception {
        Resp resp = previewInvite("c28-no-such-invite-token", newUser());
        assertThat(resp.status()).isEqualTo(404);
        assertThat(resp.code()).isEqualTo("ROLE_002");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-20: 失効・期限切れ・使用回数上限・招待先のアーカイブ・削除・プロビジョニング前・閉鎖世代の不一致は、200・valid=false・targetSlug=null（キーは出す）")
    void 無効な招待はtargetSlugなし(Scope scope) throws Exception {
        List<String> failures = new ArrayList<>();
        String table = table(scope);
        Long scopeId = fixture.scopeId(scope);
        record Condition(String name, Runnable apply, Runnable undo) { }
        List<Condition> conditions = new ArrayList<>();
        String[] holder = new String[1];
        conditions.add(new Condition("失効", () -> updateInvite(holder[0], "revoked_at = NOW()"), () -> { }));
        conditions.add(new Condition("期限切れ",
                () -> updateInvite(holder[0], "expires_at = DATE_SUB(NOW(), INTERVAL 1 DAY)"), () -> { }));
        conditions.add(new Condition("使用回数上限", () -> updateInvite(holder[0], "max_uses = 1, used_count = 1"),
                () -> { }));
        conditions.add(new Condition("アーカイブ",
                () -> jdbc.update("UPDATE " + table + " SET archived_at = NOW() WHERE id = ?", scopeId),
                () -> jdbc.update("UPDATE " + table + " SET archived_at = NULL WHERE id = ?", scopeId)));
        conditions.add(new Condition("削除",
                () -> jdbc.update("UPDATE " + table + " SET deleted_at = NOW() WHERE id = ?", scopeId),
                () -> jdbc.update("UPDATE " + table + " SET deleted_at = NULL WHERE id = ?", scopeId)));
        conditions.add(new Condition("プロビジョニング前",
                () -> jdbc.update("UPDATE " + table + " SET lifecycle_status = 'PROVISIONED' WHERE id = ?", scopeId),
                () -> jdbc.update("UPDATE " + table + " SET lifecycle_status = 'ACTIVE' WHERE id = ?", scopeId)));
        conditions.add(new Condition("閉鎖世代の不一致",
                () -> jdbc.update("UPDATE " + table + " SET closure_generation = closure_generation + 1 WHERE id = ?",
                        scopeId),
                () -> jdbc.update("UPDATE " + table + " SET closure_generation = closure_generation - 1 WHERE id = ?",
                        scopeId)));
        for (Condition condition : conditions) {
            holder[0] = issueInvite(scope, "SUPPORTER");
            condition.apply().run();
            try {
                Resp resp = previewInvite(holder[0], newUser());
                JsonNode data = resp.data();
                if (resp.status() != 200 || data.path("valid").asBoolean(true) || !data.has("targetSlug")
                        || !data.path("targetSlug").isNull()) {
                    failures.add(condition.name() + ": " + resp);
                }
            } finally {
                condition.undo().run();
            }
        }
        assertThat(failures).isEmpty();
    }

    // ───────── AC-26 招待の回帰 ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("restricted")
    @DisplayName("AC-1128-26: 限定公開 3 種で SUPPORTER 招待の発行 201・承諾 200 → SUPPORTER 在籍・詳細 200（受け入れ OFF でも）")
    void 招待で在籍(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        for (boolean enabled : List.of(true, false)) {
            setColumn(scope, "supporter_enabled", enabled);
            String token = issueInvite(scope, "SUPPORTER");
            Long invitee = newUser();
            Resp join = joinInvite(token, invitee);
            assertThat(join.status()).as("enabled=%s %s", enabled, join).isEqualTo(200);
            assertThat(activeSupporterMemberships(scope, invitee)).isEqualTo(1);
            assertThat(detailAs(scope, invitee).status()).isEqualTo(200);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restricted")
    @DisplayName("AC-1128-26: 限定公開へ変えた後の発行済み招待の承諾は 200。権限の無い発行は従来の拒否。ブロック済みの承諾は 403 TEAM_004")
    void 発行済み招待とブロック(Restricted target) throws Exception {
        Scope scope = target.scope();
        String issuedBefore = issueInvite(scope, "SUPPORTER");
        restrict(target);
        Long invitee = newUser();
        assertThat(joinInvite(issuedBefore, invitee).status()).isEqualTo(200);
        assertThat(activeSupporterMemberships(scope, invitee)).isEqualTo(1);

        Resp forbidden = perform(post(base(scope) + "/invite-tokens").contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleId\":" + roleId("SUPPORTER") + ",\"expiresIn\":\"7d\",\"maxUses\":null}"), scope,
                Actor.OUTSIDER);
        assertThat(forbidden.status()).as("%s", forbidden).isIn(403, 404);

        Long blocked = newUser();
        insertBlock(scope, blocked);
        Resp blockedJoin = joinInvite(issueInvite(scope, "SUPPORTER"), blocked);
        assertThat(blockedJoin.status()).as("%s", blockedJoin).isEqualTo(403);
        assertThat(blockedJoin.code()).isEqualTo("TEAM_004");
    }

    @Test
    @DisplayName("AC-1128-26: メンバー限定化で既存の SUPPORTER 招待は承諾 404 ROLE_002、新規発行は 403 TEAM_073")
    void メンバー限定化と招待() throws Exception {
        setColumn(Scope.TEAM, "visibility", "GUESTS_AND_ABOVE");
        String token = issueInvite(Scope.TEAM, "SUPPORTER");
        Resp change = perform(patchJson(Scope.TEAM, fixture.teamSlug, body("visibility", "MEMBERS_AND_ABOVE",
                "version", version(Scope.TEAM), "confirmSupporterRemoval", true)), Scope.TEAM, Actor.ADMIN);
        assertThat(change.status()).as("%s", change).isEqualTo(200);
        awaitEventPoolIdle();
        Resp join = joinInvite(token, newUser());
        assertThat(join.status()).isEqualTo(404);
        assertThat(join.code()).isEqualTo("ROLE_002");
        Resp issue = perform(post(base(Scope.TEAM) + "/invite-tokens").contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleId\":" + roleId("SUPPORTER") + ",\"expiresIn\":\"7d\",\"maxUses\":null}"), Scope.TEAM,
                Actor.ADMIN);
        assertThat(issue.status()).isEqualTo(403);
        assertThat(issue.code()).isEqualTo("TEAM_073");
    }

    // ───────── AC-11 招待の承諾 ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("restricted")
    @DisplayName("AC-1128-11: SYSTEM_ADMIN 単独が有効な SUPPORTER 招待を承諾すると 403 MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN。"
            + "在籍・ロールは不変、招待の使用回数は純増ゼロ（同じ招待は一般利用者がそのまま使える）")
    void SYSTEM_ADMINは招待を承諾できない(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        Long sys = fixture.user(scope, Actor.SYSTEM_ADMIN);
        String token = issueInvite(scope, "SUPPORTER");
        updateInvite(token, "max_uses = 1");
        assertThat(previewInvite(token, newUser()).data().path("valid").asBoolean())
                .as("前提: 承諾の時点で招待は有効").isTrue();

        List<String> kindsBefore = activeRoleKinds(scope, sys);
        long allMembershipsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE user_id = ?",
                Long.class, sys);
        List<String> rolesBefore = jdbc.queryForList("SELECT CONCAT(r.name, '@', COALESCE(ur.team_id, '-'), '/', "
                + "COALESCE(ur.organization_id, '-')) FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                + "WHERE ur.user_id = ? ORDER BY 1", String.class, sys);
        Long usedBefore = inviteUsedCount(token);

        Resp join = joinInvite(token, sys);
        assertThat(join.status()).as("%s", join).isEqualTo(403);
        assertThat(join.code()).isEqualTo("MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN");

        assertThat(activeRoleKinds(scope, sys)).as("在籍は不変").isEqualTo(kindsBefore).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE user_id = ?", Long.class, sys))
                .as("どのスコープにも在籍行を作らない").isEqualTo(allMembershipsBefore);
        assertThat(jdbc.queryForList("SELECT CONCAT(r.name, '@', COALESCE(ur.team_id, '-'), '/', "
                + "COALESCE(ur.organization_id, '-')) FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                + "WHERE ur.user_id = ? ORDER BY 1", String.class, sys)).as("ロールは不変").isEqualTo(rolesBefore);
        assertThat(inviteUsedCount(token)).as("使用回数の純増ゼロ").isEqualTo(usedBefore);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM invite_token_claims c JOIN invite_tokens t "
                + "ON t.id = c.token_id WHERE c.user_id = ? AND c.status <> 'RELEASED'", Long.class, sys))
                .as("確保（CLAIMED・GRANTED）を残さない").isZero();
        assertThat(allApplications(scope, sys)).isZero();
        assertThat(detailAs(scope, sys).json()).as("詳細は部外者と同一の拒否のまま")
                .isEqualTo(detailAs(scope, fixture.user(scope, Actor.OUTSIDER)).json());

        Long general = newUser();
        Resp generalJoin = joinInvite(token, general);
        assertThat(generalJoin.status()).as("上限 1 の招待が消費されていない %s", generalJoin).isEqualTo(200);
        assertThat(activeSupporterMemberships(scope, general)).isEqualTo(1);
        assertThat(inviteUsedCount(token)).isEqualTo(usedBefore + 1);
    }

    // ───────── AC-27 ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("restricted")
    @DisplayName("AC-1128-27: SUPPORTER 招待で在籍した人の申請は 409 SUPPORTER_002、行なし")
    void 招待が先で申請(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        Long invitee = newUser();
        assertThat(joinInvite(issueInvite(scope, "SUPPORTER"), invitee).status()).isEqualTo(200);
        Resp resp = followAs(scope, invitee);
        assertThat(resp.status()).isEqualTo(409);
        assertThat(resp.code()).isEqualTo("SUPPORTER_002");
        assertThat(allApplications(scope, invitee)).isZero();
    }

    // ───────── AC-28 D1 の交差 ─────────

    /** 限定公開で申請（PENDING）した後に {@code roleName} の招待を承諾した人を作る。 */
    private Long pendingThenInvited(Scope scope, String roleName) throws Exception {
        Long user = newUser();
        Resp follow = followAs(scope, user);
        assertThat(follow.status()).as("申請 %s", follow).isEqualTo(201);
        assertThat(follow.data().path("status").asText()).isEqualTo("PENDING");
        assertThat(joinInvite(issueInvite(scope, roleName), user).status()).as("招待の承諾").isEqualTo(200);
        return user;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restrictedPerScope")
    @DisplayName("AC-1128-28 (a)(b): SUPPORTER 在籍と PENDING の併存は、個別承認 204・一括承認 204（全件成功）で、在籍を増やさず申請が APPROVED")
    void D1の承認(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        Long single = pendingThenInvited(scope, "SUPPORTER");
        Resp resp = approve(scope, applicationIdOf(scope, single));
        assertThat(resp.status()).as("個別 %s", resp).isEqualTo(204);
        assertThat(applicationStatus(applicationIdOf(scope, single))).isEqualTo("APPROVED");
        assertThat(allMemberships(scope, single)).isEqualTo(1);

        Long mixed = pendingThenInvited(scope, "SUPPORTER");
        Long plain = newUser();
        assertThat(followAs(scope, plain).status()).isEqualTo(201);
        Resp bulk = bulkApprove(scope, List.of(applicationIdOf(scope, plain), applicationIdOf(scope, mixed)));
        assertThat(bulk.status()).as("一括 %s", bulk).isEqualTo(204);
        assertThat(allMemberships(scope, mixed)).as("1 人 1 行").isEqualTo(1);
        assertThat(activeSupporterMemberships(scope, plain)).isEqualTo(1);
        assertThat(applicationStatus(applicationIdOf(scope, mixed))).isEqualTo("APPROVED");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restrictedPerScope")
    @DisplayName("AC-1128-28 (c)(d): 却下は 204 で申請だけ REJECTED・在籍は残る。本人の解除は在籍と PENDING を両方消す。followStatus は在籍優先で APPROVED")
    void D1の却下と解除(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        Long rejected = pendingThenInvited(scope, "SUPPORTER");
        assertThat(followStatusAs(scope, rejected).data().path("status").asText()).isEqualTo("APPROVED");
        assertThat(entryAs(scope, fixture.slug(scope), rejected).data().path("followStatus").asText())
                .as("入口 API の followStatus も在籍優先").isEqualTo("APPROVED");
        assertThat(reject(scope, applicationIdOf(scope, rejected)).status()).isEqualTo(204);
        assertThat(applicationStatus(applicationIdOf(scope, rejected))).isEqualTo("REJECTED");
        assertThat(activeSupporterMemberships(scope, rejected)).isEqualTo(1);

        Long leaver = pendingThenInvited(scope, "SUPPORTER");
        assertThat(unfollowAs(scope, leaver).status()).isEqualTo(204);
        assertThat(activeMemberships(scope, leaver)).isZero();
        assertThat(allApplications(scope, leaver)).isZero();
        assertThat(followStatusAs(scope, leaver).data().path("status").asText()).isEqualTo("NONE");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restrictedPerScope")
    @DisplayName("AC-1128-28 (e): MEMBER 招待を承諾した PENDING の人の個別承認は 409 MEMBERSHIP_ACTIVE_EXISTS、混ぜた一括も 409 で全体が巻き戻る。却下は 204")
    void D1の対象外_MEMBER(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        Long member = pendingThenInvited(scope, "MEMBER");
        Long app = applicationIdOf(scope, member);
        Resp single = approve(scope, app);
        assertThat(single.status()).as("%s", single).isEqualTo(409);
        assertThat(single.code()).isEqualTo("MEMBERSHIP_ACTIVE_EXISTS");
        Long plain = newUser();
        assertThat(followAs(scope, plain).status()).isEqualTo(201);
        Resp bulk = bulkApprove(scope, List.of(applicationIdOf(scope, plain), app));
        assertThat(bulk.status()).as("%s", bulk).isEqualTo(409);
        assertThat(bulk.code()).isEqualTo("MEMBERSHIP_ACTIVE_EXISTS");
        assertThat(applicationStatus(applicationIdOf(scope, plain))).isEqualTo("PENDING");
        assertThat(activeSupporterMemberships(scope, member)).isZero();
        assertThat(allMemberships(scope, plain)).isZero();
        assertThat(applicationStatus(app)).isEqualTo("PENDING");
        assertThat(reject(scope, app).status()).isEqualTo(204);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restrictedPerScope")
    @DisplayName("AC-1128-28 (f): 処理済み（APPROVED・REJECTED）の申請の再承認は 409 SUPPORTER_004")
    void 処理済みの再承認(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        Long a = newUser();
        Long b = newUser();
        Long appA = insertPending(scope, a);
        Long appB = insertPending(scope, b);
        assertThat(approve(scope, appA).status()).isEqualTo(204);
        assertThat(reject(scope, appB).status()).isEqualTo(204);
        for (Long app : List.of(appA, appB)) {
            Resp resp = approve(scope, app);
            assertThat(resp.status()).as("%s", resp).isEqualTo(409);
            assertThat(resp.code()).isEqualTo("SUPPORTER_004");
        }
    }

    // ───────── AC-13b ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("restrictedPerScope")
    @DisplayName("AC-1128-13b: PENDING の人が MEMBER 招待を承諾した後、状態は PENDING、本人の解除は 404 SUPPORTER_007 で全部不変、管理者の却下は 204 で正規所属は不変")
    void 正規所属とPENDINGの併存(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        Long member = pendingThenInvited(scope, "MEMBER");
        Long app = applicationIdOf(scope, member);
        assertThat(followStatusAs(scope, member).data().path("status").asText()).isEqualTo("PENDING");
        List<String> kinds = activeRoleKinds(scope, member);
        List<String> roles = userRoleNames(scope, member);
        assertThat(kinds).containsExactly("MEMBER");

        Resp leave = unfollowAs(scope, member);
        assertThat(leave.status()).as("%s", leave).isEqualTo(404);
        assertThat(leave.code()).isEqualTo("SUPPORTER_007");
        assertThat(activeRoleKinds(scope, member)).isEqualTo(kinds);
        assertThat(userRoleNames(scope, member)).isEqualTo(roles);
        assertThat(applicationStatus(app)).isEqualTo("PENDING");

        assertThat(reject(scope, app).status()).isEqualTo(204);
        assertThat(applicationStatus(app)).isEqualTo("REJECTED");
        assertThat(activeRoleKinds(scope, member)).isEqualTo(kinds);
        assertThat(userRoleNames(scope, member)).isEqualTo(roles);
    }
}
