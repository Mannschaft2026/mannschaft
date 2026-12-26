package com.mannschaft.app.supporter;

import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261010-1128: ブロックとサポーター申請（御裁可 C1。AC-1128-22〜25）の結合試験（実 MySQL・MockMvc）。
 *
 * <ul>
 *   <li>申請前からのブロック: 限定公開は入口 404（不在と同一）・申請 403 {@code VISIBILITY_001}、PUBLIC は申請 403 {@code TEAM_004}。行なし。</li>
 *   <li>PENDING の後のブロック: 個別・一括承認は 403 {@code TEAM_004} で全体を巻き戻す。却下はできる。</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1128 ブロックと申請・承認（C1。AC-1128-22〜25）")
class SupporterBlockIT extends RestrictedSupporterItSupport {

    @ParameterizedTest(name = "{0}")
    @MethodSource("restricted")
    @DisplayName("AC-1128-22: 限定公開でブロック済みの部外者は、入口 404（不在と同一）、申請 403 VISIBILITY_001（AC-06 の応答と status・code・message が一致）、行なし")
    void 申請前のブロック_限定公開(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        Long blocked = newUser();
        insertBlock(scope, blocked);
        Long reference = newUser();

        String absent = shape(entryAs(scope, NO_SUCH_SLUG, blocked));
        assertThat(absent).as("不在 slug").startsWith("404 " + (scope == Scope.TEAM ? "TEAM_001" : "ORG_001"));
        assertThat(shape(entryAs(scope, fixture.slug(scope), blocked))).isEqualTo(absent);

        setColumn(scope, "supporter_enabled", false);
        Resp ac06 = followAs(scope, reference); // 限定公開 × OFF の部外者（AC-06 の応答）
        setColumn(scope, "supporter_enabled", true);
        Resp resp = followAs(scope, blocked);
        assertThat(resp.code()).as("%s", resp).isEqualTo("VISIBILITY_001");
        assertThat(shape(resp)).isEqualTo(shape(ac06));
        assertThat(allApplications(scope, blocked) + allMemberships(scope, blocked)).isZero();
    }

    @ParameterizedTest(name = "{0} autoApprove={1}")
    @MethodSource("publicScopesAndAuto")
    @DisplayName("AC-1128-23: PUBLIC でブロック済みの利用者の申請は 403 TEAM_004、行なし（自動承認 ON・OFF とも）")
    void 申請前のブロック_PUBLIC(Scope scope, boolean autoApprove) throws Exception {
        setAutoApprove(scope, autoApprove);
        Long blocked = newUser();
        insertBlock(scope, blocked);
        Resp resp = followAs(scope, blocked);
        assertThat(resp.status()).as("%s", resp).isEqualTo(403);
        assertThat(resp.code()).isEqualTo("TEAM_004");
        assertThat(allApplications(scope, blocked) + allMemberships(scope, blocked)).isZero();
    }

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> publicScopesAndAuto() {
        return java.util.stream.Stream.of(Scope.values()).flatMap(s -> java.util.stream.Stream.of(
                org.junit.jupiter.params.provider.Arguments.of(s, true),
                org.junit.jupiter.params.provider.Arguments.of(s, false)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restrictedAndPublic")
    @DisplayName("AC-1128-24: PENDING の後にブロックされた人の個別承認は 403 TEAM_004、申請は PENDING のまま・在籍なし。却下はできる（204）")
    void PENDING後のブロック_個別(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        setAutoApprove(scope, false);
        Long applicant = newUser();
        Long app = insertPending(scope, applicant);
        assertThat(block(scope, applicant).status()).isBetween(200, 299);
        Resp resp = approve(scope, app);
        assertThat(resp.status()).as("%s", resp).isEqualTo(403);
        assertThat(resp.code()).isEqualTo("TEAM_004");
        assertThat(applicationStatus(app)).isEqualTo("PENDING");
        assertThat(allMemberships(scope, applicant)).isZero();
        assertThat(reject(scope, app).status()).isEqualTo(204);
        assertThat(applicationStatus(app)).isEqualTo("REJECTED");
    }

    @Test
    @DisplayName("AC-1128-24（中-1 の回帰）: メンバー限定のチームに残った PENDING の却下は 204（TEAM_073 を出さない）")
    void メンバー限定のPENDINGは却下できる() throws Exception {
        Long applicant = newUser();
        Long app = insertPending(Scope.TEAM, applicant);
        setColumn(Scope.TEAM, "visibility", "MEMBERS_AND_ABOVE");
        Resp resp = reject(Scope.TEAM, app);
        assertThat(resp.status()).as("%s", resp).isEqualTo(204);
        assertThat(applicationStatus(app)).isEqualTo("REJECTED");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-25: ブロック済みを 1 件含む一括承認は 403 TEAM_004 で全体が巻き戻り、他も PENDING・在籍 0。除いた一括は 204")
    void PENDING後のブロック_一括(Scope scope) throws Exception {
        setColumn(scope, "visibility", scope == Scope.TEAM ? "SUPPORTERS_AND_ABOVE" : "PRIVATE");
        Long blocked = newUser();
        Long a = newUser();
        Long b = newUser();
        Long blockedApp = insertPending(scope, blocked);
        Long appA = insertPending(scope, a);
        Long appB = insertPending(scope, b);
        assertThat(block(scope, blocked).status()).isBetween(200, 299);
        Resp resp = perform(bulkApproveRequest(scope, List.of(appA, blockedApp, appB)), scope, Actor.ADMIN);
        assertThat(resp.status()).as("%s", resp).isEqualTo(403);
        assertThat(resp.code()).isEqualTo("TEAM_004");
        for (Long app : List.of(appA, blockedApp, appB)) {
            assertThat(applicationStatus(app)).isEqualTo("PENDING");
        }
        assertThat(allMemberships(scope, a) + allMemberships(scope, b) + allMemberships(scope, blocked)).isZero();

        assertThat(bulkApprove(scope, List.of(appA, appB)).status()).isEqualTo(204);
        assertThat(activeSupporterMemberships(scope, a)).isEqualTo(1);
        assertThat(activeSupporterMemberships(scope, b)).isEqualTo(1);
    }
}
