package com.mannschaft.app.supporter;

import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.scopecontent.AbstractSupporterScopeIT;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261010-1127: サポーターの自己登録の関所（C1''。陣立て書 §2.3）と、OFF・閉鎖中の既存の扱いの結合試験
 * （実 MySQL・MockMvc。AC-1127-13・15・16・19・20・21・24）。並行の競合は {@link SupporterSelfRegistrationRaceIT}。
 *
 * <p>AC-16 の期待値は「殿の補正」中-1 の表に従う（現行の検査順は変えない。機能ゲート開放中・通常アカウント）。
 * 閲覧資格の有無は、同じ利用者の内部詳細 API（GET）が 200 かどうかで決める。</p>
 *
 * <table>
 *   <tr><th>閲覧資格</th><th>受け入れ</th><th>在籍</th><th>期待値</th></tr>
 *   <tr><td>なし</td><td>ON/OFF</td><td>不問</td><td>403 VISIBILITY_001（CMP-261010-1128: 限定公開 3 種 × ON の在籍なしは 201 PENDING）</td></tr>
 *   <tr><td>あり</td><td>OFF</td><td>なし・あり</td><td>403 MEMBERSHIP_SUPPORTER_DISABLED</td></tr>
 *   <tr><td>あり</td><td>ON</td><td>あり</td><td>409 SUPPORTER_002</td></tr>
 *   <tr><td>あり・限定公開</td><td>ON</td><td>なし</td><td>CMP-261010-1128: 201 PENDING（メンバー限定は 403 VISIBILITY_001）</td></tr>
 * </table>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1127 サポーターの自己登録の関所と OFF・閉鎖中の扱い")
class SupporterSelfRegistrationGuardIT extends AbstractSupporterScopeIT {

    private MockHttpServletRequestBuilder follow(Scope scope) {
        return post("/api/v1/{path}/{slug}/follow", scope.path(), fixture.slug(scope));
    }

    private Resp followAs(Scope scope, Long userId) throws Exception {
        return performAs(follow(scope), userId);
    }

    private long rowsOf(Scope scope, Long userId) {
        return allApplications(scope, userId) + jdbc.queryForObject("SELECT COUNT(*) FROM memberships "
                + "WHERE scope_type = ? AND scope_id = ? AND user_id = ? AND role_kind = 'SUPPORTER'", Long.class,
                scope.name(), fixture.scopeId(scope), userId);
    }

    // ───────── AC-13 ─────────

    @ParameterizedTest
    @EnumSource(Scope.class)
    @DisplayName("AC-1127-13: PUBLIC・ON・開放中でも SYSTEM_ADMIN 単独のフォローは 403 MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN で、在籍も申請も作られない")
    void SYSTEM_ADMINはフォローできない(Scope scope) throws Exception {
        for (boolean auto : new boolean[]{true, false}) {
            setAutoApprove(scope, auto);
            Long sys = fixture.user(scope, Actor.SYSTEM_ADMIN);
            Resp resp = followAs(scope, sys);
            assertThat(resp.status()).as("auto=%s %s", auto, resp).isEqualTo(403);
            assertThat(resp.code()).isEqualTo("MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN");
            assertThat(rowsOf(scope, sys)).isZero();
        }
    }

    // ───────── AC-15 ─────────

    @ParameterizedTest
    @EnumSource(Scope.class)
    @DisplayName("AC-1127-15: PUBLIC で未所属の人のフォローは、OFF なら 403 MEMBERSHIP_SUPPORTER_DISABLED、ON なら 201（自動承認 false は PENDING・true は APPROVED）")
    void PUBLICのフォロー(Scope scope) throws Exception {
        setColumn(scope, "supporter_enabled", false);
        Long off = newUser();
        Resp disabled = followAs(scope, off);
        assertThat(disabled.status()).isEqualTo(403);
        assertThat(disabled.code()).isEqualTo("MEMBERSHIP_SUPPORTER_DISABLED");
        assertThat(rowsOf(scope, off)).isZero();

        setColumn(scope, "supporter_enabled", true);
        setAutoApprove(scope, false);
        Long manual = newUser();
        assertThat(followAs(scope, manual).status()).isEqualTo(201);
        assertThat(applications(scope, manual, "PENDING")).isEqualTo(1);
        setAutoApprove(scope, true);
        Long auto = newUser();
        assertThat(followAs(scope, auto).status()).isEqualTo(201);
        assertThat(activeMemberships(scope, auto)).isEqualTo(1);
    }

    // ───────── AC-16 ─────────

    @Test
    @DisplayName("AC-1127-16 / CMP-261010-1128 AC-05: 限定公開（チーム 3 値・組織 PRIVATE）× ON/OFF × 区分（部外者・在籍なし GUEST・在籍付き GUEST・MEMBER）の期待値。"
            + "限定公開 × ON × 在籍なしは 201 PENDING（在籍なし）、メンバー限定は VISIBILITY_001 だけ（TEAM_073 を出さない）。拒否は行を作らない")
    void 限定公開への自己登録は申請として成り立つ() throws Exception {
        List<String> failures = new ArrayList<>();
        record Target(Scope scope, String visibility) { }
        List<Target> targets = List.of(new Target(Scope.TEAM, "GUESTS_AND_ABOVE"),
                new Target(Scope.TEAM, "SUPPORTERS_AND_ABOVE"), new Target(Scope.TEAM, "MEMBERS_AND_ABOVE"),
                new Target(Scope.ORGANIZATION, "PRIVATE"), new Target(Scope.TEAM, "PUBLIC"),
                new Target(Scope.ORGANIZATION, "PUBLIC"));
        for (Target target : targets) {
            Scope scope = target.scope();
            setColumn(scope, "visibility", target.visibility());
            for (boolean enabled : new boolean[]{true, false}) {
                setColumn(scope, "supporter_enabled", enabled);
                for (Actor actor : actors(Actor.OUTSIDER, Actor.GUEST, Actor.GUEST_ENROLLED, Actor.MEMBER)) {
                    Long userId = fixture.user(scope, actor);
                    boolean viewable = performAs(get("/api/v1/{path}/{slug}", scope.path(), fixture.slug(scope)),
                            userId).status() == 200;
                    boolean enrolled = activeMemberships(scope, userId) > 0;
                    boolean restricted = !"PUBLIC".equals(target.visibility());
                    boolean membersOnly = "MEMBERS_AND_ABOVE".equals(target.visibility());
                    if (!restricted && !enrolled && enabled) {
                        continue; // PUBLIC・ON・在籍なしは AC-15 の範囲（登録が成り立つ）
                    }
                    long rowsBefore = rowsOf(scope, userId);
                    long membershipsBefore = activeMemberships(scope, userId);
                    Resp resp = followAs(scope, userId);
                    String expected;
                    if (!viewable) {
                        // 閲覧できない人: 入口資格（限定公開 3 種・ON・メンバー限定でない）があれば申請が成り立つ
                        expected = restricted && enabled && !membersOnly ? (enrolled ? "409 SUPPORTER_002" : "201 PENDING")
                                : "403 VISIBILITY_001";
                    } else if (!enabled) {
                        expected = "403 MEMBERSHIP_SUPPORTER_DISABLED";
                    } else if (enrolled) {
                        expected = "409 SUPPORTER_002";
                    } else if (membersOnly) {
                        expected = "403 VISIBILITY_001";
                    } else {
                        expected = "201 PENDING"; // 限定公開の閲覧者（在籍なし GUEST）も常に手動承認
                    }
                    String actual = resp.status() + " " + (resp.status() == 201 ? resp.data().path("status").asText()
                            : resp.code());
                    long rowsAfter = rowsOf(scope, userId);
                    boolean rowsOk = expected.startsWith("201")
                            ? applications(scope, userId, "PENDING") == 1 && rowsAfter == rowsBefore + 1
                                    && activeMemberships(scope, userId) == membershipsBefore
                            : rowsAfter == rowsBefore;
                    if (!expected.equals(actual) || !rowsOk) {
                        failures.add(String.format(Locale.ROOT, "%s %s ON=%s %s（閲覧=%s 在籍=%s）: 期待 %s / 実際 %s・行 %d→%d",
                                scope, target.visibility(), enabled, actor, viewable, enrolled, expected, actual,
                                rowsBefore, rowsAfter));
                    }
                    // 成功した申請を次の組合せへ持ち越さない（同じ fixture の利用者を使い回すため）
                    jdbc.update("DELETE FROM supporter_applications WHERE scope_type = ? AND scope_id = ? AND user_id = ?",
                            scope.name(), fixture.scopeId(scope), userId);
                }
            }
        }
        assertThat(failures).as("期待と違った組み合わせ").isEmpty();
    }

    // ───────── AC-19 / 20 ─────────

    @ParameterizedTest
    @EnumSource(Scope.class)
    @DisplayName("AC-1127-19/20: OFF にしても既存のサポーター・PENDING は変わらず、管理者の承認・却下・一括承認は 204、APPROVED の本人の解除・PENDING の本人の取消もできる")
    void OFFは既存に触れない(Scope scope) throws Exception {
        Long approveTarget = newUser();
        Long rejectTarget = newUser();
        Long bulkTarget = newUser();
        Long cancelTarget = newUser();
        Long approveId = insertPending(scope, approveTarget);
        Long rejectId = insertPending(scope, rejectTarget);
        Long bulkId = insertPending(scope, bulkTarget);
        insertPending(scope, cancelTarget);
        long supportersBefore = activeSupporters(scope);
        long pendingBefore = pendingApplications(scope);

        Resp off = perform(patchJson(scope, fixture.slug(scope), body("supporterEnabled", false, "version",
                version(scope))), scope, Actor.ADMIN);
        assertThat(off.status()).as("%s", off).isEqualTo(200);
        assertThat(activeSupporters(scope)).isEqualTo(supportersBefore);
        assertThat(pendingApplications(scope)).isEqualTo(pendingBefore);

        String base = "/api/v1/" + scope.path() + "/" + fixture.slug(scope);
        assertThat(perform(post(base + "/supporter-applications/{id}/approve", approveId), scope, Actor.ADMIN)
                .status()).as("OFF でも承認できる（関所は自己登録だけ）").isEqualTo(204);
        assertThat(perform(post(base + "/supporter-applications/{id}/reject", rejectId), scope, Actor.DEPUTY_ADMIN)
                .status()).isEqualTo(204);
        assertThat(perform(post(base + "/supporter-applications/bulk-approve").contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("applicationIds", List.of(bulkId)))), scope,
                Actor.ADMIN).status()).isEqualTo(204);
        assertThat(activeMemberships(scope, approveTarget)).isEqualTo(1);
        assertThat(activeMemberships(scope, bulkTarget)).isEqualTo(1);

        assertThat(perform(delete(base + "/follow"), scope, Actor.SUPPORTER).status()).as("APPROVED の本人の解除")
                .isEqualTo(204);
        assertThat(performAs(delete(base + "/follow"), cancelTarget).status()).as("PENDING の本人の取消")
                .isEqualTo(204);
        assertThat(applications(scope, cancelTarget, "PENDING")).isZero();
    }

    @Test
    @DisplayName("AC-1127-19: 限定公開（チーム GUESTS_AND_ABOVE・組織 PRIVATE）でも、既存の PENDING の承認には PUBLIC の検査を当てない（0159 の関所を通れば承認できる）")
    void 承認には公開範囲の検査を当てない() throws Exception {
        setColumn(Scope.TEAM, "visibility", "GUESTS_AND_ABOVE");
        setColumn(Scope.ORGANIZATION, "visibility", "PRIVATE");
        for (Scope scope : Scope.values()) {
            Long applicant = newUser();
            Long id = insertPending(scope, applicant);
            Resp resp = perform(post("/api/v1/{path}/{slug}/supporter-applications/{id}/approve", scope.path(),
                    fixture.slug(scope), id), scope, Actor.ADMIN);
            assertThat(resp.status()).as("%s %s", scope, resp).isEqualTo(204);
            assertThat(activeMemberships(scope, applicant)).isEqualTo(1);
        }
        setColumn(Scope.TEAM, "visibility", "MEMBERS_AND_ABOVE");
        Long late = newUser();
        Long id = insertPending(Scope.TEAM, late);
        Resp membersOnly = perform(post("/api/v1/teams/{slug}/supporter-applications/{id}/approve", fixture.teamSlug, id),
                Scope.TEAM, Actor.ADMIN);
        assertThat(membersOnly.code()).as("0159 の関所は従来どおり").isEqualTo("TEAM_073");
    }

    // ───────── AC-21 閉鎖中 ─────────

    @ParameterizedTest
    @EnumSource(Scope.class)
    @ExtendedScopeClosed
    @DisplayName("AC-1127-21: 閉鎖中でも PATCH の supporterEnabled は 200 で保存され、サポーターの全 API は 403 FEATURE_GATE_001、詳細のサポーター数は 0")
    void 閉鎖中(Scope scope) throws Exception {
        Long pending = insertPending(scope, newUser());
        Resp off = perform(patchJson(scope, fixture.slug(scope), body("supporterEnabled", false, "version",
                version(scope))), scope, Actor.ADMIN);
        assertThat(off.status()).as("%s", off).isEqualTo(200);
        assertThat(supporterEnabled(scope)).isFalse();
        Resp on = perform(patchJson(scope, fixture.slug(scope), body("supporterEnabled", true, "version",
                version(scope))), scope, Actor.ADMIN);
        assertThat(on.status()).isEqualTo(200);
        assertThat(supporterEnabled(scope)).isTrue();

        String base = "/api/v1/" + scope.path() + "/" + fixture.slug(scope);
        List<MockHttpServletRequestBuilder> closed = List.of(
                post(base + "/follow"), delete(base + "/follow"), get(base + "/follow/status"),
                get(base + "/supporters"), get(base + "/supporter-applications"),
                post(base + "/supporter-applications/{id}/approve", pending),
                post(base + "/supporter-applications/{id}/reject", pending),
                post(base + "/supporter-applications/bulk-approve").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("applicationIds", List.of(pending)))),
                get(base + "/supporter-settings"),
                put(base + "/supporter-settings").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("autoApprove", false))));
        for (MockHttpServletRequestBuilder request : closed) {
            Actor actor = request == closed.get(0) ? Actor.OUTSIDER : Actor.ADMIN;
            Resp resp = perform(request, scope, actor);
            assertThat(resp.status()).as("%s", resp).isEqualTo(403);
            assertThat(resp.code()).as("%s", resp).isEqualTo("FEATURE_GATE_001");
        }
        assertThat(pendingApplications(scope)).as("閉鎖中に何も再開しない").isEqualTo(1);
        Resp detail = perform(get(base), scope, Actor.ADMIN);
        assertThat(detail.data().path("social").path("supporterCount").asLong()).isZero();

        // 再開（管理 API で閉鎖キーを ON。キャッシュが落ちる）すると、閉鎖中に保存した ON がフォローに効く。
        setAutoApprove(scope, true);
        Resp reopen = performAs(put("/api/v1/system-admin/feature-flags/" + ExtendedScopeClosed.CLOSURE_KEY)
                .with(user(String.valueOf(fixture.user(scope, Actor.SYSTEM_ADMIN))).roles("SYSTEM_ADMIN"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"isEnabled\":true}"), null);
        assertThat(reopen.status()).as("%s", reopen).isEqualTo(200);
        Long applicant = newUser();
        Resp follow = performAs(post(base + "/follow"), applicant);
        assertThat(follow.status()).as("再開後は閉鎖中に保存した ON が効く: %s", follow).isEqualTo(201);
        assertThat(activeMemberships(scope, applicant)).isEqualTo(1);
    }

    // ───────── AC-24 関所の本数 ─────────

    @ParameterizedTest
    @EnumSource(Scope.class)
    @DisplayName("AC-1127-24: 自己登録の関所は、申請者の users のロック 1 本と対象スコープの共有ロック 1 本、在籍の判定は非ロック読み 2 本（1127 による SQL の増分はチーム +1・組織 +3）")
    void 関所のロックの本数(Scope scope) throws Exception {
        setAutoApprove(scope, false);
        Long applicant = newUser();
        List<String> sqls;
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            assertThat(followAs(scope, applicant).status()).isEqualTo(201);
            sqls = capture.capturedSqls();
        }
        String scopeTable = scope == Scope.TEAM ? "teams" : "organizations";
        long userLocks = sqls.stream().map(s -> s.toLowerCase(Locale.ROOT))
                .filter(s -> s.contains(" users") && s.contains("for update")).count();
        long scopeShares = sqls.stream().map(s -> s.toLowerCase(Locale.ROOT))
                .filter(s -> s.contains(" " + scopeTable) && (s.contains("for share") || s.contains("lock in share mode")))
                .count();
        assertThat(userLocks).as("申請者の users の FOR UPDATE: %s", sqls).isEqualTo(1);
        assertThat(scopeShares).as("%s の共有ロック: %s", scopeTable, sqls).isEqualTo(1);
        // CMP-261010-1127 再検分（低）: 自己登録の取引での在籍の判定（利用者・スコープの等値）は users 行のロック前と後の 2 本（後の 1 本が 1127 の増分）。どちらも
        // ロック読みにしない（在籍の不存在範囲のギャップロックを持ったまま INSERT しない）。1127 による増分は
        // チーム +1（在籍の再確認。users・teams のロックは 0159 の関所から置き換え）、組織 +3（users・organizations・在籍の再確認）。
        List<String> membershipReads = sqls.stream().map(s -> s.toLowerCase(Locale.ROOT))
                .filter(s -> s.startsWith("select") && s.contains(" memberships ") && s.contains("scope_id=?")).toList();
        assertThat(membershipReads).as("在籍の読み: %s", sqls).hasSize(2);
        assertThat(membershipReads).as("在籍はロック読みしない")
                .noneMatch(s -> s.contains("for update") || s.contains("for share") || s.contains("lock in share mode"));
    }
}
