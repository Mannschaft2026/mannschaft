package com.mannschaft.app.supporter;

import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261010-1128: 入口 API {@code GET /api/v1/{teams|organizations}/{slug}/supporter-entry}（陣立て書 §2.1-1）の結合試験
 * （実 MySQL・MockMvc・実 Security フィルタ。AC-1128-07・08・09・11・21 の組織版）。
 *
 * <ul>
 *   <li>資格あり（未削除・未アーカイブ・プロビジョニング済み・受け入れ ON・メンバー限定でない・ブロックされていない）: 200 で
 *       キーは {@code scopeType}・{@code name}・{@code followStatus} だけ。</li>
 *   <li>資格なしは、同じスコープ種別の不在 slug と status・{@code error.code}・{@code error.message} が一致する 404
 *       （チーム {@code TEAM_001}・組織 {@code ORG_001}）。呼び出し者のロールで変わらない。</li>
 *   <li>優先順位: 未認証 401 → 上限超過 429（{@link SupporterEntryRateLimitIT}）→ 閉鎖中 403 {@code FEATURE_GATE_001} → 404／200。</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1128 サポーター申請の入口 API（200・一律 404・優先順位・運営アカウント）")
class SupporterEntryApiIT extends RestrictedSupporterItSupport {

    // ───────── AC-07 ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("restrictedAndPublic")
    @DisplayName("AC-1128-07: 限定公開 3 種 × ON・PUBLIC × ON で部外者に 200。キーは scopeType・name・followStatus だけ")
    void 資格ありは200(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        Resp resp = entryAs(scope, fixture.slug(scope), fixture.user(scope, Actor.OUTSIDER));
        assertThat(resp.status()).as("%s", resp).isEqualTo(200);
        JsonNode data = resp.data();
        Set<String> keys = new TreeSet<>();
        data.fieldNames().forEachRemaining(keys::add);
        assertThat(keys).as("応答のキー集合（中身を返さない）").containsExactly("followStatus", "name", "scopeType");
        assertThat(data.path("scopeType").asText()).isEqualTo(scope.name());
        assertThat(data.path("name").asText()).isEqualTo(name(scope));
        assertThat(data.path("followStatus").asText()).isEqualTo("NONE");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restricted")
    @DisplayName("AC-1128-07: followStatus は本人の状態（申請後は PENDING）")
    void 申請後はPENDING(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        Long applicant = newUser();
        insertPending(scope, applicant);
        Resp resp = entryAs(scope, fixture.slug(scope), applicant);
        assertThat(resp.status()).as("%s", resp).isEqualTo(200);
        assertThat(resp.data().path("followStatus").asText()).isEqualTo("PENDING");
    }

    // ───────── AC-08 ─────────

    /** 資格なしの状態（9 通り。不在 slug は基準）。 */
    enum Ineligible {
        DELETED, ARCHIVED, MEMBERS_ONLY_ON, MEMBERS_ONLY_OFF, RESTRICTED_OFF, PUBLIC_OFF, PROVISIONED, BLOCKED_RESTRICTED
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-08: 論理削除・アーカイブ・メンバー限定（ON/OFF）・限定公開 × OFF・PUBLIC × OFF・プロビジョニング前・ブロック済み（限定公開）は、"
            + "不在 slug と status・error.code・error.message が一致する 404。呼び出し者のロール（ADMIN 本人を含む）で変わらない")
    void 資格なしは不在と同一の404(Scope scope) throws Exception {
        String notFoundCode = scope == Scope.TEAM ? "TEAM_001" : "ORG_001";
        Long outsider = fixture.user(scope, Actor.OUTSIDER);
        Resp absent = entryAs(scope, NO_SUCH_SLUG, outsider);
        assertThat(absent.status()).as("不在 slug: %s", absent).isEqualTo(404);
        assertThat(absent.code()).as("不在 slug").isEqualTo(notFoundCode);
        String expected = shape(absent);

        List<String> failures = new ArrayList<>();
        for (Ineligible state : Ineligible.values()) {
            if (scope == Scope.ORGANIZATION && (state == Ineligible.MEMBERS_ONLY_ON || state == Ineligible.MEMBERS_ONLY_OFF)) {
                continue; // メンバー限定はチームだけの段
            }
            resetScope(scope);
            Long caller = outsider;
            switch (state) {
                case DELETED -> jdbc.update("UPDATE " + table(scope) + " SET deleted_at = NOW() WHERE id = ?",
                        fixture.scopeId(scope));
                case ARCHIVED -> jdbc.update("UPDATE " + table(scope) + " SET archived_at = NOW() WHERE id = ?",
                        fixture.scopeId(scope));
                case MEMBERS_ONLY_ON -> setColumn(scope, "visibility", "MEMBERS_AND_ABOVE");
                case MEMBERS_ONLY_OFF -> {
                    setColumn(scope, "visibility", "MEMBERS_AND_ABOVE");
                    setColumn(scope, "supporter_enabled", false);
                }
                case RESTRICTED_OFF -> {
                    setColumn(scope, "visibility", scope == Scope.TEAM ? "SUPPORTERS_AND_ABOVE" : "PRIVATE");
                    setColumn(scope, "supporter_enabled", false);
                }
                case PUBLIC_OFF -> setColumn(scope, "supporter_enabled", false);
                case PROVISIONED -> setColumn(scope, "lifecycle_status", "PROVISIONED");
                case BLOCKED_RESTRICTED -> {
                    setColumn(scope, "visibility", scope == Scope.TEAM ? "GUESTS_AND_ABOVE" : "PRIVATE");
                    caller = newUser();
                    insertBlock(scope, caller);
                }
                default -> throw new IllegalStateException(state.name());
            }
            for (Long who : state == Ineligible.BLOCKED_RESTRICTED ? List.of(caller)
                    : List.of(outsider, fixture.user(scope, Actor.ADMIN), fixture.user(scope, Actor.MEMBER),
                            fixture.user(scope, Actor.OTHER_ADMIN), fixture.user(scope, Actor.SYSTEM_ADMIN))) {
                Resp resp = entryAs(scope, fixture.slug(scope), who);
                if (!shape(resp).equals(expected)) {
                    failures.add(state + " user=" + who + ": 期待 " + expected + " / 実際 " + shape(resp));
                }
            }
        }
        resetScope(scope);
        assertThat(failures).as("不在 slug と応答が違った状態").isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-08/21: 同じ言語で、不在 slug の 404 の本文全体（status・code・message）と資格なしの本文が一致する（Accept-Language ごと）")
    void 言語ごとに一致(Scope scope) throws Exception {
        setColumn(scope, "supporter_enabled", false);
        for (String lang : List.of("ja", "en")) {
            Resp absent = performAs(entry(scope, NO_SUCH_SLUG).header("Accept-Language", lang),
                    fixture.user(scope, Actor.OUTSIDER));
            Resp off = performAs(entry(scope, fixture.slug(scope)).header("Accept-Language", lang),
                    fixture.user(scope, Actor.OUTSIDER));
            assertThat(absent.status()).as("%s %s", lang, absent).isEqualTo(404);
            assertThat(absent.code()).isEqualTo(scope == Scope.TEAM ? "TEAM_001" : "ORG_001");
            assertThat(shape(off)).as(lang).isEqualTo(shape(absent));
        }
    }

    // ───────── AC-09 優先順位 ─────────

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-09: 未認証は 401（資格の有無・不在で変わらない）")
    void 未認証は401(Scope scope) throws Exception {
        for (String slug : List.of(fixture.slug(scope), NO_SUCH_SLUG)) {
            assertThat(entryAs(scope, slug, null).status()).as(slug).isEqualTo(401);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @ExtendedScopeClosed
    @DisplayName("AC-1128-09: 閉鎖中は資格の有無・不在に関わらず 403 FEATURE_GATE_001、未認証かつ閉鎖中は 401")
    void 閉鎖中は403(Scope scope) throws Exception {
        Long outsider = fixture.user(scope, Actor.OUTSIDER);
        Resp eligible = entryAs(scope, fixture.slug(scope), outsider);
        setColumn(scope, "supporter_enabled", false);
        Resp ineligible = entryAs(scope, fixture.slug(scope), outsider);
        Resp absent = entryAs(scope, NO_SUCH_SLUG, outsider);
        for (Resp resp : List.of(eligible, ineligible, absent)) {
            assertThat(resp.status()).as("%s", resp).isEqualTo(403);
            assertThat(resp.code()).as("%s", resp).isEqualTo("FEATURE_GATE_001");
        }
        assertThat(entryAs(scope, fixture.slug(scope), null).status()).as("未認証かつ閉鎖中").isEqualTo(401);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-09（回帰）: 保護者同意待ちの利用者は既存の先行ゲートどおり 403 AUTH_070（入口・申請とも）")
    void 保護者同意待ちは既存の先行ゲート(Scope scope) throws Exception {
        Long minor = newUser();
        UsernamePasswordAuthenticationToken token = UsernamePasswordAuthenticationToken.authenticated(
                String.valueOf(minor), null, List.of());
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("ppc", true);
        token.setDetails(details);
        for (var request : List.of(entry(scope, fixture.slug(scope)), post(base(scope) + "/follow"))) {
            Resp resp = performAs(request.with(authentication(token)), null);
            assertThat(resp.status()).as("%s", resp).isEqualTo(403);
            assertThat(resp.code()).isEqualTo("AUTH_070");
        }
        assertThat(allApplications(scope, minor)).isZero();
    }

    // ───────── AC-11 運営アカウント ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("restricted")
    @DisplayName("AC-1128-11: SYSTEM_ADMIN 単独の入口 API は部外者と同一（資格ありは同じ 200 の本文、資格なしは同じ 404）")
    void SYSTEM_ADMINは部外者と同一(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        Resp outsider = entryAs(scope, fixture.slug(scope), fixture.user(scope, Actor.OUTSIDER));
        Resp sys = entryAs(scope, fixture.slug(scope), fixture.user(scope, Actor.SYSTEM_ADMIN));
        assertThat(outsider.status()).as("%s", outsider).isEqualTo(200);
        assertThat(sys.json()).as("資格あり").isEqualTo(outsider.json());
        setColumn(scope, "supporter_enabled", false);
        assertThat(shape(entryAs(scope, fixture.slug(scope), fixture.user(scope, Actor.SYSTEM_ADMIN))))
                .isEqualTo(shape(entryAs(scope, NO_SUCH_SLUG, fixture.user(scope, Actor.OUTSIDER))))
                .startsWith("404");
    }

    // ───────── AC-21 チームの一律 404（ロールだけ残った元管理者）・組織版 ─────────

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-21: メンバー限定（組織は OFF）では、管理者本人・在籍を失ってロールだけ残った元管理者を含め誰にでも不在と同じ 404")
    void 元管理者にも一律404(Scope scope) throws Exception {
        Long formerAdmin = newUser();
        tx.executeWithoutResult(t -> com.mannschaft.app.support.test.MembershipTestHelper.insertUserRole(em, formerAdmin,
                "ADMIN", scope == Scope.TEAM ? fixture.teamId : null, scope == Scope.TEAM ? null : fixture.orgId));
        if (scope == Scope.TEAM) {
            setColumn(scope, "visibility", "MEMBERS_AND_ABOVE");
        } else {
            setColumn(scope, "supporter_enabled", false);
        }
        String expected = shape(entryAs(scope, NO_SUCH_SLUG, formerAdmin));
        assertThat(expected).startsWith("404 " + (scope == Scope.TEAM ? "TEAM_001" : "ORG_001"));
        for (Long who : List.of(formerAdmin, fixture.user(scope, Actor.ADMIN), fixture.user(scope, Actor.OUTSIDER))) {
            assertThat(shape(entryAs(scope, fixture.slug(scope), who))).as("user=%s", who).isEqualTo(expected);
        }
    }

    // ───────── 補助 ─────────

    private void resetScope(Scope scope) {
        jdbc.update("UPDATE " + table(scope) + " SET visibility = 'PUBLIC', supporter_enabled = 1, deleted_at = NULL, "
                + "archived_at = NULL, lifecycle_status = 'ACTIVE' WHERE id = ?", fixture.scopeId(scope));
        jdbc.update(scope == Scope.TEAM ? "DELETE FROM team_blocks WHERE team_id = ?"
                : "DELETE FROM organization_blocks WHERE organization_id = ?", fixture.scopeId(scope));
    }
}
