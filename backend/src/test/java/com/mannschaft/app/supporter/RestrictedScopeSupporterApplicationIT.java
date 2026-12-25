package com.mannschaft.app.supporter;

import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261010-1128: 限定公開のチーム・組織へのサポーター申請の結合試験（実 MySQL・MockMvc・実 Security フィルタ。
 * AC-1128-01〜04・06・11（申請）・12・13・14・29）。
 *
 * <p>限定公開 3 種 × 受け入れ ON では、閲覧できない人も {@code POST …/follow} で申請でき、常に手動承認（PENDING。御裁可 A1）。
 * 承認（個別・一括。204）で SUPPORTER 在籍ができ、詳細が見えるようになる。拒否の外部応答は {@code VISIBILITY_001}
 * （{@code TEAM_073} を出さない）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1128 限定公開へのサポーター申請（成立・手動承認・承認で閲覧可・拒否・取消・重複・SQL 本数）")
class RestrictedScopeSupporterApplicationIT extends RestrictedSupporterItSupport {

    // ───────── AC-01 ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("restricted")
    @DisplayName("AC-1128-01: 限定公開 3 種 × ON で、部外者・他組織（他チーム）の ADMIN の申請は 201 {status: PENDING}、PENDING 1 行、在籍なし")
    void 申請が成り立つ(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        for (Long applicant : List.of(fixture.user(scope, Actor.OUTSIDER), fixture.user(scope, Actor.OTHER_ADMIN))) {
            assertThat(detailAs(scope, applicant).status()).as("前提: 閲覧できない").isEqualTo(403);
            Resp resp = followAs(scope, applicant);
            assertThat(resp.status()).as("%s user=%s %s", target, applicant, resp).isEqualTo(201);
            assertThat(resp.data().path("status").asText()).isEqualTo("PENDING");
            assertThat(applications(scope, applicant, "PENDING")).isEqualTo(1);
            assertThat(activeMemberships(scope, applicant)).isZero();
        }
    }

    // ───────── AC-02 ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("restricted")
    @DisplayName("AC-1128-02: 設定行なし（既定 true）・autoApprove=true 明示のどちらでも、限定公開 3 種は PENDING で在籍なし")
    void 限定公開は常に手動承認(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        jdbc.update("DELETE FROM supporter_settings WHERE scope_type = ? AND scope_id = ?", scope.name(),
                fixture.scopeId(scope));
        Long withoutSettings = newUser();
        Resp first = followAs(scope, withoutSettings);
        assertThat(first.status()).as("設定行なし %s", first).isEqualTo(201);
        assertThat(first.data().path("status").asText()).isEqualTo("PENDING");
        assertThat(activeMemberships(scope, withoutSettings)).isZero();

        setAutoApprove(scope, true);
        Long explicit = newUser();
        Resp second = followAs(scope, explicit);
        assertThat(second.status()).as("autoApprove=true %s", second).isEqualTo(201);
        assertThat(second.data().path("status").asText()).isEqualTo("PENDING");
        assertThat(applications(scope, explicit, "PENDING")).isEqualTo(1);
        assertThat(activeMemberships(scope, explicit)).isZero();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-02（回帰）: PUBLIC は従来どおり自動承認（設定行なし）で即時に SUPPORTER 在籍")
    void PUBLICは即時承認(Scope scope) throws Exception {
        jdbc.update("DELETE FROM supporter_settings WHERE scope_type = ? AND scope_id = ?", scope.name(),
                fixture.scopeId(scope));
        Long applicant = newUser();
        Resp resp = followAs(scope, applicant);
        assertThat(resp.status()).isEqualTo(201);
        assertThat(resp.data().path("status").asText()).isEqualTo("APPROVED");
        assertThat(activeSupporterMemberships(scope, applicant)).isEqualTo(1);
    }

    // ───────── AC-03 ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("restricted")
    @DisplayName("AC-1128-03: 申請を ADMIN が個別承認（204）・DEPUTY_ADMIN が一括承認（204）すると SUPPORTER 在籍ができ、申請者の詳細 GET が 403 → 200。却下では 403 のまま")
    void 承認で閲覧可(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        Long single = newUser();
        Long bulk = newUser();
        Long rejected = newUser();
        for (Long applicant : List.of(single, bulk, rejected)) {
            assertThat(followAs(scope, applicant).status()).isEqualTo(201);
            assertThat(detailAs(scope, applicant).status()).as("承認前は見えない").isEqualTo(403);
        }
        assertThat(approve(scope, applicationIdOf(scope, single)).status()).isEqualTo(204);
        assertThat(perform(bulkApproveRequest(scope, List.of(applicationIdOf(scope, bulk))), scope, Actor.DEPUTY_ADMIN)
                .status()).isEqualTo(204);
        assertThat(reject(scope, applicationIdOf(scope, rejected)).status()).isEqualTo(204);

        for (Long approved : List.of(single, bulk)) {
            assertThat(activeSupporterMemberships(scope, approved)).isEqualTo(1);
            assertThat(detailAs(scope, approved).status()).as("承認後は見える").isEqualTo(200);
        }
        assertThat(activeMemberships(scope, rejected)).isZero();
        assertThat(detailAs(scope, rejected).status()).as("却下では見えないまま").isEqualTo(403);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restrictedPerScope")
    @DisplayName("AC-1128-03: 詳細 200 と子コンテンツは別判定。承認されたサポーターに SUPPORTERS_AND_ABOVE の記事は見え、MEMBERS_ONLY の記事は見えない")
    void 子コンテンツは各自の公開範囲(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        String key = UUID.randomUUID().toString().substring(0, 8);
        String supportersSlug = "c28-sup-" + key;
        String membersSlug = "c28-mem-" + key;
        tx.executeWithoutResult(t -> {
            for (String[] post : List.of(new String[] {supportersSlug, "SUPPORTERS_AND_ABOVE"},
                    new String[] {membersSlug, "MEMBERS_ONLY"})) {
                em.persist(BlogPostEntity.builder()
                        .teamId(scope == Scope.TEAM ? fixture.teamId : null)
                        .organizationId(scope == Scope.TEAM ? null : fixture.orgId)
                        .authorId(fixture.user(scope, Actor.ADMIN))
                        .title("1128 の記事 " + post[0]).slug(post[0]).body("1128 の本文")
                        .postType(PostType.BLOG).visibility(Visibility.valueOf(post[1])).status(PostStatus.PUBLISHED)
                        .readingTimeMinutes((short) 1).build());
            }
            em.flush();
        });
        Long applicant = newUser();
        assertThat(followAs(scope, applicant).status()).isEqualTo(201);
        assertThat(approve(scope, applicationIdOf(scope, applicant)).status()).isEqualTo(204);

        String param = scope == Scope.TEAM ? "teamId" : "organizationId";
        Resp supporters = performAs(get("/api/v1/blog/posts/{slug}", supportersSlug)
                .param(param, String.valueOf(fixture.scopeId(scope))), applicant);
        Resp members = performAs(get("/api/v1/blog/posts/{slug}", membersSlug)
                .param(param, String.valueOf(fixture.scopeId(scope))), applicant);
        assertThat(detailAs(scope, applicant).status()).isEqualTo(200);
        assertThat(supporters.status()).as("SUPPORTERS_AND_ABOVE の記事 %s", supporters).isEqualTo(200);
        assertThat(members.status()).as("MEMBERS_ONLY の記事 %s", members).isNotEqualTo(200);
    }

    // ───────── AC-04 ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("restricted")
    @DisplayName("AC-1128-04: 在籍の無い GUEST の申請は 201 PENDING、在籍のある人（MEMBER・在籍付き GUEST・SUPPORTER）は 409 SUPPORTER_002")
    void 閲覧者の申請(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        Long guest = fixture.user(scope, Actor.GUEST);
        Resp resp = followAs(scope, guest);
        assertThat(resp.status()).as("%s", resp).isEqualTo(201);
        assertThat(resp.data().path("status").asText()).isEqualTo("PENDING");
        assertThat(activeMemberships(scope, guest)).isZero();
        for (Actor enrolled : actors(Actor.MEMBER, Actor.GUEST_ENROLLED, Actor.SUPPORTER)) {
            Resp conflict = followAs(scope, fixture.user(scope, enrolled));
            assertThat(conflict.status()).as("%s %s", enrolled, conflict).isEqualTo(409);
            assertThat(conflict.code()).isEqualTo("SUPPORTER_002");
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restricted")
    @DisplayName("AC-1128-04（実測の固定）: 在籍を失って user_roles の ADMIN だけ残った元管理者は、詳細 GET が 200（直接ロールで所属扱い）で、申請は 201 PENDING")
    void 元管理者の申請(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        Long formerAdmin = newUser();
        tx.executeWithoutResult(t -> com.mannschaft.app.support.test.MembershipTestHelper.insertUserRole(em, formerAdmin,
                "ADMIN", scope == Scope.TEAM ? fixture.teamId : null, scope == Scope.TEAM ? null : fixture.orgId));
        assertThat(detailAs(scope, formerAdmin).status()).as("詳細 GET（試練の実測で固定）").isEqualTo(200);
        Resp resp = followAs(scope, formerAdmin);
        assertThat(resp.status()).as("%s", resp).isEqualTo(201);
        assertThat(resp.data().path("status").asText()).isEqualTo("PENDING");
        assertThat(activeMemberships(scope, formerAdmin)).isZero();
    }

    @Test
    @DisplayName("AC-1128-04（EC-10）: GUEST ロールの人が申請・承認で SUPPORTER 在籍を持っても、続くメンバー限定化（0159 の後始末）で在籍も GUEST も 0 になり矛盾しない")
    void GUESTとSUPPORTER在籍の併存() throws Exception {
        Restricted target = new Restricted(Scope.TEAM, "GUESTS_AND_ABOVE");
        restrict(target);
        Long guest = fixture.user(Scope.TEAM, Actor.GUEST);
        assertThat(followAs(Scope.TEAM, guest).status()).isEqualTo(201);
        assertThat(approve(Scope.TEAM, applicationIdOf(Scope.TEAM, guest)).status()).isEqualTo(204);
        assertThat(activeSupporterMemberships(Scope.TEAM, guest)).isEqualTo(1);
        assertThat(userRoleNames(Scope.TEAM, guest)).contains("GUEST");

        Resp toMembersOnly = perform(patchJson(Scope.TEAM, fixture.teamSlug, body("visibility", "MEMBERS_AND_ABOVE",
                "version", version(Scope.TEAM), "confirmSupporterRemoval", true)), Scope.TEAM, Actor.ADMIN);
        assertThat(toMembersOnly.status()).as("%s", toMembersOnly).isEqualTo(200);
        awaitEventPoolIdle();
        assertThat(activeSupporterMemberships(Scope.TEAM, guest)).isZero();
        assertThat(userRoleNames(Scope.TEAM, guest)).doesNotContain("GUEST", "SUPPORTER");
    }

    // ───────── AC-06 ─────────

    @Test
    @DisplayName("AC-1128-06: メンバー限定（ON/OFF）・限定公開 × OFF の部外者の申請は 403 VISIBILITY_001（現行と status・code・message が一致。TEAM_073 を出さない）。限定公開 × OFF の閲覧者は 403 MEMBERSHIP_SUPPORTER_DISABLED。どれも行を作らない")
    void 拒否の外部応答() throws Exception {
        Long probe = fixture.user(Scope.TEAM, Actor.OUTSIDER);
        setColumn(Scope.TEAM, "visibility", "SUPPORTERS_AND_ABOVE");
        setColumn(Scope.TEAM, "supporter_enabled", false);
        // 基準: 1127 から変わらない「限定公開 × OFF の部外者」の 403 VISIBILITY_001
        Resp reference = followAs(Scope.TEAM, probe);
        assertThat(reference.code()).isEqualTo("VISIBILITY_001");
        String expected = shape(reference);
        List<String> failures = new ArrayList<>();
        record Case(Scope scope, String visibility, boolean enabled) { }
        for (Case c : List.of(new Case(Scope.TEAM, "MEMBERS_AND_ABOVE", true), new Case(Scope.TEAM, "MEMBERS_AND_ABOVE", false),
                new Case(Scope.TEAM, "GUESTS_AND_ABOVE", false), new Case(Scope.TEAM, "SUPPORTERS_AND_ABOVE", false),
                new Case(Scope.ORGANIZATION, "PRIVATE", false))) {
            setColumn(c.scope(), "visibility", c.visibility());
            setColumn(c.scope(), "supporter_enabled", c.enabled());
            for (Long who : List.of(fixture.user(c.scope(), Actor.OUTSIDER), fixture.user(c.scope(), Actor.OTHER_ADMIN))) {
                Resp resp = followAs(c.scope(), who);
                if (!shape(resp).equals(expected) || allApplications(c.scope(), who) + activeMemberships(c.scope(), who) != 0) {
                    failures.add(String.format(Locale.ROOT, "%s: user=%s 期待 %s / 実際 %s", c, who, expected, shape(resp)));
                }
            }
        }
        assertThat(failures).isEmpty();

        setColumn(Scope.TEAM, "visibility", "GUESTS_AND_ABOVE");
        setColumn(Scope.TEAM, "supporter_enabled", false);
        Resp viewer = followAs(Scope.TEAM, fixture.user(Scope.TEAM, Actor.GUEST));
        assertThat(viewer.status()).isEqualTo(403);
        assertThat(viewer.code()).as("閲覧者は従来どおり").isEqualTo("MEMBERSHIP_SUPPORTER_DISABLED");
        assertThat(allApplications(Scope.TEAM, fixture.user(Scope.TEAM, Actor.GUEST))).isZero();
    }

    // ───────── AC-11 ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("restricted")
    @DisplayName("AC-1128-11: SYSTEM_ADMIN 単独の申請は 403 MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN で行なし。詳細は部外者と同一の拒否")
    void SYSTEM_ADMINは申請できない(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        Long sys = fixture.user(scope, Actor.SYSTEM_ADMIN);
        Resp resp = followAs(scope, sys);
        assertThat(resp.status()).as("%s", resp).isEqualTo(403);
        assertThat(resp.code()).isEqualTo("MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN");
        assertThat(allApplications(scope, sys) + allMemberships(scope, sys)).isZero();
        Resp outsiderDetail = detailAs(scope, fixture.user(scope, Actor.OUTSIDER));
        assertThat(detailAs(scope, sys).json()).isEqualTo(outsiderDetail.json());
    }

    // ───────── AC-12 ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("restricted")
    @DisplayName("AC-1128-12: PENDING の間は、詳細・メンバー一覧・申請一覧など中身の API が部外者と同一の拒否のまま")
    void 承認待ちの間は見えない(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        Long applicant = newUser();
        assertThat(followAs(scope, applicant).status()).isEqualTo(201);
        Long outsider = fixture.user(scope, Actor.OUTSIDER);
        for (String path : List.of("", "/members", "/supporters", "/supporter-applications")) {
            Resp mine = performAs(get(base(scope) + path), applicant);
            Resp theirs = performAs(get(base(scope) + path), outsider);
            assertThat(mine.status()).as("%s %s", path, mine).isEqualTo(theirs.status()).isGreaterThanOrEqualTo(400);
            assertThat(mine.json()).as(path).isEqualTo(theirs.json());
        }
    }

    // ───────── AC-13 ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("restricted")
    @DisplayName("AC-1128-13: PENDING の非閲覧者は DELETE /follow で 204・申請行は消える。受け入れ OFF に変わった後も 204 で取り消せる。APPROVED の解除で在籍が終わり詳細は 403 に戻る")
    void 取消と解除(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        Long cancel = newUser();
        Long cancelAfterOff = newUser();
        Long leaver = newUser();
        for (Long u : List.of(cancel, cancelAfterOff, leaver)) {
            assertThat(followAs(scope, u).status()).isEqualTo(201);
        }
        assertThat(unfollowAs(scope, cancel).status()).isEqualTo(204);
        assertThat(allApplications(scope, cancel)).isZero();

        assertThat(approve(scope, applicationIdOf(scope, leaver)).status()).isEqualTo(204);
        assertThat(detailAs(scope, leaver).status()).isEqualTo(200);
        assertThat(unfollowAs(scope, leaver).status()).isEqualTo(204);
        assertThat(activeMemberships(scope, leaver)).isZero();
        assertThat(detailAs(scope, leaver).status()).as("解除後は見えない").isEqualTo(403);

        setColumn(scope, "supporter_enabled", false);
        assertThat(unfollowAs(scope, cancelAfterOff).status()).as("OFF 後の本人取消（1127 C1''）").isEqualTo(204);
        assertThat(allApplications(scope, cancelAfterOff)).isZero();
    }

    // ───────── AC-14 ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("restricted")
    @DisplayName("AC-1128-14: 2 回目の申請は 409 SUPPORTER_001（PENDING・REJECTED・APPROVED の残骸とも）")
    void 重複は409(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        Long pending = newUser();
        assertThat(followAs(scope, pending).status()).isEqualTo(201);
        Resp again = followAs(scope, pending);
        assertThat(again.status()).isEqualTo(409);
        assertThat(again.code()).isEqualTo("SUPPORTER_001");
        for (String leftover : List.of("REJECTED", "APPROVED")) {
            Long user = newUser();
            jdbc.update("INSERT INTO supporter_applications (scope_type, scope_id, user_id, status, created_at, updated_at) "
                    + "VALUES (?, ?, ?, ?, NOW(), NOW())", scope.name(), fixture.scopeId(scope), user, leftover);
            Resp resp = followAs(scope, user);
            assertThat(resp.status()).as("%s の残骸 %s", leftover, resp).isEqualTo(409);
            assertThat(resp.code()).isEqualTo("SUPPORTER_001");
            assertThat(allApplications(scope, user)).isEqualTo(1);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restricted")
    @DisplayName("AC-1128-14: 2 スレッド同時の申請でも行は 1 件、片方は 201・もう片方は 409 SUPPORTER_001、500 なし")
    void 同時申請でも1件(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        for (int i = 0; i < 10; i++) {
            Long applicant = newUser();
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Resp>> futures = new ArrayList<>();
            for (int t = 0; t < 2; t++) {
                futures.add(async(() -> {
                    assertThat(start.await(30, TimeUnit.SECONDS)).isTrue();
                    return followAs(scope, applicant);
                }));
            }
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Resp> f : futures) {
                statuses.add(f.get(60, TimeUnit.SECONDS).status());
            }
            assertThat(statuses).as("回目 %d", i).containsExactlyInAnyOrder(201, 409);
            assertThat(allApplications(scope, applicant)).isEqualTo(1);
        }
    }

    // ───────── AC-29 SQL の本数 ─────────

    private List<String> capture(ThrowingRunnable work) throws Exception {
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            work.run();
            return capture.capturedSqls().stream().map(s -> s.toLowerCase(Locale.ROOT)).toList();
        }
    }

    interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static long count(List<String> sqls, String fragment) {
        return sqls.stream().filter(s -> s.contains(fragment)).count();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restrictedAndPublic")
    @DisplayName("AC-1128-29: 自己登録 1 件あたり、ブロックの照会は 1 本。限定公開の経路は自動承認の設定を読まない（−1）、PUBLIC の経路は従来どおり 1 本読む")
    void 自己登録のSQL本数(Restricted target) throws Exception {
        restrict(target);
        Scope scope = target.scope();
        setAutoApprove(scope, false);
        Long applicant = newUser();
        List<String> sqls = capture(() -> assertThat(followAs(scope, applicant).status()).isEqualTo(201));
        String blocks = scope == Scope.TEAM ? " team_blocks" : " organization_blocks";
        assertThat(count(sqls, blocks)).as("ブロックの照会: %s", sqls).isEqualTo(1);
        boolean restrictedPath = !"PUBLIC".equals(target.visibility());
        assertThat(count(sqls, " supporter_settings")).as("設定の取得: %s", sqls).isEqualTo(restrictedPath ? 0 : 1);
    }

    /** 申請者の投影（取引の外。{@code (id, user_id)} だけを読む）。 */
    private static boolean isProjection(String sql) {
        return sql.startsWith("select") && sql.contains(" from supporter_applications") && !sql.contains("for update");
    }

    /** 申請行のロック読み（IN の 1 本）。 */
    private static boolean isApplicationLock(String sql) {
        return sql.startsWith("select") && sql.contains(" from supporter_applications") && sql.contains("for update");
    }

    /** users 行のロック（承認前は申請者全員を ID 順の IN 1 本、join の中は 1 人ずつ）。 */
    private static boolean isUsersLock(String sql) {
        return sql.startsWith("select") && sql.contains(" from users ") && sql.contains("for update");
    }

    private static boolean isBlockLookup(String sql, Scope scope) {
        return sql.contains(scope == Scope.TEAM ? " from team_blocks " : " from organization_blocks ");
    }

    /** 在籍の一括判定（{@code MembershipService#findActiveRoleKinds}。申請者全員を IN の 1 本で読む）。 */
    private static boolean isBulkMembershipLookup(String sql) {
        return sql.startsWith("select") && sql.contains(" from memberships ") && sql.contains("user_id in (");
    }

    /** IN の並びの長さ（件数）を畳んで、件数の違う要求の SQL を比べられるようにする。 */
    private static String normalizeInList(String sql) {
        return sql.replaceAll("in \\((\\?,)*\\?\\)", "in (?)");
    }

    /**
     * 承認の SQL を「承認前の一括判定（在籍の一括判定まで）」と「その後（既存の {@code join} のループと書き込み）」に分ける。
     * 在籍の一括判定がちょうど 1 本あることもここで確かめる。
     */
    private static List<List<String>> splitAtBulkMembershipLookup(List<String> sqls) {
        List<Integer> at = new ArrayList<>();
        for (int i = 0; i < sqls.size(); i++) {
            if (isBulkMembershipLookup(sqls.get(i))) {
                at.add(i);
            }
        }
        assertThat(at).as("在籍の一括判定はちょうど 1 本: %s", sqls).hasSize(1);
        return List.of(sqls.subList(0, at.get(0) + 1), sqls.subList(at.get(0) + 1, sqls.size()));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-29: 承認・一括承認は、投影 1 本・承認前の users のロック 1 本（join の中の取り直しを合わせて 1 + 件数）・"
            + "申請のロック読み 1 本・ブロック 1 本・在籍の一括判定 1 本。"
            + "承認前の一括判定は件数（2・4 件）で本数も形も変わらず、件数に比例するのは既存の join のループだけ")
    void 承認のSQL本数(Scope scope) throws Exception {
        Long single = insertPending(scope, newUser());
        List<Long> bulk2 = List.of(insertPending(scope, newUser()), insertPending(scope, newUser()));
        List<Long> bulk4 = List.of(insertPending(scope, newUser()), insertPending(scope, newUser()),
                insertPending(scope, newUser()), insertPending(scope, newUser()));
        List<String> singleSqls = capture(() -> assertThat(approve(scope, single).status()).isEqualTo(204));
        List<String> bulk2Sqls = capture(() -> assertThat(bulkApprove(scope, bulk2).status()).isEqualTo(204));
        List<String> bulk4Sqls = capture(() -> assertThat(bulkApprove(scope, bulk4).status()).isEqualTo(204));

        List<List<String>> befores = new ArrayList<>();
        List<Integer> applicantCounts = List.of(1, bulk2.size(), bulk4.size());
        List<List<String>> all = List.of(singleSqls, bulk2Sqls, bulk4Sqls);
        for (int k = 0; k < all.size(); k++) {
            List<String> sqls = all.get(k);
            int applicants = applicantCounts.get(k);
            List<List<String>> parts = splitAtBulkMembershipLookup(sqls);
            List<String> before = parts.get(0);
            List<String> after = parts.get(1);
            assertThat(before.stream().filter(RestrictedScopeSupporterApplicationIT::isProjection).count())
                    .as("投影の取得: %s", sqls).isEqualTo(1);
            assertThat(before.stream().filter(RestrictedScopeSupporterApplicationIT::isUsersLock).count())
                    .as("users のロック（ID 順の IN 1 本）: %s", sqls).isEqualTo(1);
            assertThat(before.stream().filter(RestrictedScopeSupporterApplicationIT::isApplicationLock).count())
                    .as("申請のロック読み: %s", sqls).isEqualTo(1);
            assertThat(before.stream().filter(s -> isBlockLookup(s, scope)).count())
                    .as("ブロックの照会: %s", sqls).isEqualTo(1);
            assertThat(before.stream().filter(s -> s.contains(" from memberships ")).count())
                    .as("承認前の在籍の読みは一括判定の 1 本だけ: %s", sqls).isEqualTo(1);
            assertThat(after).as("join のループと書き込みは投影・申請のロック・ブロック・在籍の一括判定を繰り返さない")
                    .noneMatch(s -> isProjection(s) || isApplicationLock(s) || isBlockLookup(s, scope)
                            || isBulkMembershipLookup(s));
            // 既存の MembershipService#join は 1 人ごとに本人の users 行を取り直す（同じ取引で取得済みのロックの再取得）。
            // 件数に比例するのはこの join のループだけで、承認前の一括ロック（IN の 1 本）と合わせて 1 + 件数 本に固定する。
            assertThat(after.stream().filter(RestrictedScopeSupporterApplicationIT::isUsersLock).count())
                    .as("join のループの users のロックは件数どおり（%d 人）: %s", applicants, sqls).isEqualTo(applicants);
            assertThat(sqls.stream().filter(RestrictedScopeSupporterApplicationIT::isUsersLock).count())
                    .as("users のロックの総数は 1 + 件数: %s", sqls).isEqualTo(1 + applicants);
            assertThat(sqls.stream().filter(s -> s.startsWith("select") && s.contains(" supporter_applications")
                    && !s.contains("for update") && s.contains(".id=?")).count())
                    .as("申請の実体を ID で 1 件ずつ読まない（findById の置き換え）: %s", sqls).isZero();
            befores.add(before.stream().map(RestrictedScopeSupporterApplicationIT::normalizeInList).toList());
        }
        assertThat(befores.get(2)).as("承認前の一括判定は 2 件と 4 件で同じ本数・同じ形（件数に比例しない）")
                .isEqualTo(befores.get(1));
        // 後半（join のループと書き込み）は、既存の join 1 件あたりの種類別の本数（下の表）× 件数 ＋ 件数によらない書き込み
        // （申請の APPROVED への更新。JDBC のバッチで 1 本）に一致する。
        // 一括の在籍判定の後に申請者ごとの memberships の単件 SELECT などを足すと、ここで種類別の本数がずれて赤になる。
        Map<String, Long> perJoin = joinStatementsPerApplicant(scope);
        for (int k = 0; k < all.size(); k++) {
            int applicants = applicantCounts.get(k);
            Map<String, Long> expected = new TreeMap<>(Map.of("update supporter_applications", 1L));
            perJoin.forEach((kind, n) -> expected.merge(kind, n * applicants, Long::sum));
            assertThat(statementKinds(splitAtBulkMembershipLookup(all.get(k)).get(1)))
                    .as("join のループ以降の種類別の本数（%d 件 = 1 件あたり %s × %d ＋ 申請の更新 1 本）", applicants, perJoin,
                            applicants)
                    .isEqualTo(expected);
        }
    }

    /**
     * 既存の {@code MembershipService#join}（SUPPORTER の入会）が申請者 1 人あたりに発行する SQL の種類別の本数
     * （2026-12-23 の実測で固定。join を変えたらここを見直す）。種類は「文の種別 + 主の表」。
     */
    private static Map<String, Long> joinStatementsPerApplicant(Scope scope) {
        Map<String, Long> m = new TreeMap<>();
        m.put("select users", 1L); // 本人の users 行の取り直し（FOR UPDATE）
        m.put("select memberships", 2L); // 在籍の有無・過去行の確認
        m.put("insert memberships", 1L);
        m.put("insert role_permission_cache_generations", 1L);
        m.put("select role_permission_cache_generations", 1L);
        if (scope == Scope.TEAM) {
            m.put("select teams", 3L); // 0159 の判定（FOR SHARE）・slug の解決・人数の更新前のロック
            m.put("select (subquery)", 1L); // 人数の数え直し
            m.put("update teams", 1L); // member_count
        } else {
            m.put("select organizations", 1L); // slug の解決
        }
        return m;
    }

    private static final java.util.regex.Pattern MAIN_TABLE = java.util.regex.Pattern.compile(
            "^(select)\\b.*?\\bfrom\\s+(\\(|[a-z_]+)|^(insert)\\s+into\\s+([a-z_]+)|^(update)\\s+([a-z_]+)|^(delete)\\s+from\\s+([a-z_]+)",
            java.util.regex.Pattern.DOTALL);

    /** SQL を「文の種別 + 主の表」で数える。 */
    private static Map<String, Long> statementKinds(List<String> sqls) {
        Map<String, Long> kinds = new TreeMap<>();
        for (String sql : sqls) {
            java.util.regex.Matcher m = MAIN_TABLE.matcher(sql.strip());
            String kind = "other: " + sql;
            if (m.find()) {
                for (int g = 1; g < m.groupCount(); g += 2) {
                    if (m.group(g) != null) {
                        String table = m.group(g + 1);
                        kind = m.group(g) + " " + ("(".equals(table) ? "(subquery)" : table);
                        break;
                    }
                }
            }
            kinds.merge(kind, 1L, Long::sum);
        }
        return kinds;
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-29: 入口 API はスコープ行の読みが 1 本の固定問い合わせ（資格あり・なしで同じ）")
    void 入口のSQL本数(Scope scope) throws Exception {
        Long caller = newUser();
        String table = " " + table(scope);
        List<String> eligible = capture(() -> assertThat(entryAs(scope, fixture.slug(scope), caller).status()).isEqualTo(200));
        setColumn(scope, "supporter_enabled", false);
        List<String> ineligible = capture(() -> assertThat(entryAs(scope, fixture.slug(scope), caller).status()).isEqualTo(404));
        for (List<String> sqls : List.of(eligible, ineligible)) {
            assertThat(sqls.stream().filter(s -> s.startsWith("select") && s.contains(table + " ")).count())
                    .as("スコープ行の読み: %s", sqls).isEqualTo(1);
        }
    }
}
