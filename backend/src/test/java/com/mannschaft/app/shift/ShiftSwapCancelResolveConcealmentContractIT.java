package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.RoleClaimResolver;
import com.mannschaft.app.auth.service.StatusClaimResolver;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.shift.dto.ResolveSwapRequestRequest;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.entity.ShiftSwapRequestEntity;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.repository.ShiftSwapRequestRepository;
import com.mannschaft.app.shift.service.ShiftManageAccessGate;
import com.mannschaft.app.shift.service.ShiftSwapFacade;
import com.mannschaft.app.shift.service.ShiftSwapService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.repository.TeamRepository;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.assertj.core.api.SoftAssertions;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261224-1608（試練）: シフト交代の取消・承認/却下（と承諾の拒否）で、依頼を閲覧できない人には不在の依頼と同一の応答を返す。
 *
 * <p>是正前は、申請者本人以外の取消（{@code DELETE /api/v1/shifts/swap-requests/{id}}）・承認/却下（{@code POST …/{id}/resolve}）を
 * 拒否するとき、同じチームの所属者（一般メンバー・SUPPORTER・user_roles にだけ ADMIN／DEPUTY_ADMIN が残る元管理者）に 403
 * {@code COMMON_002}、不在の ID に 404 {@code SHIFT_005} を返していた。一覧に出ない依頼の実在が ID を順に叩くだけで割れた。
 * 承諾（{@code POST …/{id}/accept}）も SUPPORTER・元管理者に同じ割れ方が残っていた。</p>
 *
 * <p>本 IT が固定する受け入れ条件（陣立て書 CMP-261224-1608 第 2 版の「確定仕様の区分」と AC。マスター裁定 2026-12-29 Q1 A′・
 * Q2 a・Q3 是・Q4 403 維持）:</p>
 * <ul>
 *   <li>① 依頼者本人以外で、依頼を管理者の形で閲覧できない人（一般メンバー〔指名された人・承諾者・全体募集を見ている人を含む〕・
 *       閲覧切替 OFF の権限なし DEPUTY_ADMIN・SUPPORTER・元管理者・他チームの管理者・部外者・チームロールの無い SYSTEM_ADMIN）は、
 *       取消・承認/却下（と承諾の拒否）で、不在の ID と status・本文 JSON 全体・Content-Type まで同一の 404 {@code SHIFT_005}。
 *       公開/未公開・依頼の状態・action に依らず（状態の 409・action の 400 まで届かない）、DB は変わらない（AC-1〜5・AC-9）。</li>
 *   <li>② 403 {@code COMMON_002} を残すのは、閲覧切替 ON の権限なし DEPUTY_ADMIN の取消・承認/却下（AC-6）、管理者の形の人の
 *       承諾の資格不足（AC-9）、依頼者本人の承認/却下（AC-8）だけ。</li>
 *   <li>③ 正当な操作者の業務上の応答（204・200・409 {@code SHIFT_013}・409 {@code SHIFT_012}・指名外の受諾の承認 403）は変えない
 *       （AC-7・AC-8）。④ 未認証 401・形式違反 400 は認可より前に決まり、実在と無関係に同じ（AC-11〜13）。</li>
 * </ul>
 *
 * <p>組み合わせは陣立て書 §4 の代表（m-5）で組む: 親は PUBLISHED・COLLECTING（公開側）と DRAFT・ARCHIVED_UNPUBLISHED（未公開）、
 * 依頼の状態は取消が PENDING・ACCEPTED・CANCELLED、承認/却下が ACCEPTED・PENDING・APPROVED、宛先は操作者を指名（鈴木さんの形。
 * PENDING 以外では操作者が承諾者）・他人を指名・全体募集・宛先 null の SPECIFIC。閲覧切替で結果が変わるのは閲覧切替の対象
 * （権限なし DEPUTY と、memberships が SUPPORTER で user_roles が DEPUTY の食い違う人）だけで、一般メンバーは代表で ON も確かめる。
 * 拒否の同一性（不在との比較）と DB 不変は、どの代表でも確かめる。</p>
 *
 * <p>管理者の承認の回帰のうち、受諾者の資格喪失・すり替わりの 409 {@code SHIFT_018}、時間の重なる割当の 409 {@code SHIFT_042}、
 * 割当履歴の増え方は既存の {@code ShiftSwapApprovalAssignmentContractIT}・{@code ShiftSlotAssignOverlapConcurrencyIT}・
 * {@code ShiftSwapApprovalAtomicityConcurrencyIT} が固定する（AC-7）。承諾の成功条件は {@code ShiftSwapAcceptDesignationContractIT}
 * が固定する（AC-10）。実 JWT・実 Security フィルタ・実 Facade/Service・Testcontainers MySQL を通し、fixture はテスト TX 内で
 * 作って rollback する。</p>
 */
@AutoConfigureMockMvc(print = MockMvcPrint.NONE, addFilters = true)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261224-1608: 交代の取消・承認/却下・承諾で、閲覧できない人には不在と同一の 404（実Security）")
class ShiftSwapCancelResolveConcealmentContractIT extends AbstractMySqlIntegrationTest {

    private static final String SWAPS = "/api/v1/shifts/swap-requests";
    private static final long ABSENT_ID = Long.MAX_VALUE;

    enum Actor {
        /** 部長（在籍＋user_roles ADMIN）。 */
        ADMIN,
        /** シフト管理の権限ありの副部長（在籍＋DEPUTY_ADMIN＋MANAGE_SHIFTS）。 */
        DEPUTY_WITH,
        /** シフト管理の権限なしの副部長（閲覧切替 OFF なら一般メンバー、ON なら閲覧だけ）。 */
        DEPUTY_WITHOUT,
        /** 一般の部員（田中さん。宛先の形 ACTOR では指名された鈴木さん・承諾者の役）。 */
        MEMBER,
        /** 公開チームのサポーター。 */
        SUPPORTER,
        /** memberships は SUPPORTER、user_roles は DEPUTY_ADMIN の食い違う人（閲覧切替 ON なら管理者の形で閲覧できる）。 */
        SUPPORTER_DEPUTY,
        /** 元部長（memberships 無し・user_roles ADMIN だけ残る）。 */
        USER_ROLES_ONLY_ADMIN,
        /** 元副部長（memberships 無し・user_roles DEPUTY_ADMIN だけ残る）。 */
        USER_ROLES_ONLY_DEPUTY,
        /** 野球部の部長（他チームの ADMIN）。 */
        OTHER_ADMIN,
        /** 部外者の佐藤さん。 */
        OUTSIDER,
        /** チームロールの無い SYSTEM_ADMIN。 */
        SYSTEM_ADMIN,
        /** 依頼者本人の山田さん。 */
        REQUESTER
    }

    /** 親のシフト表の代表（PUBLISHED は publishedAt 必須。公開履歴なしの ARCHIVED が未公開 ARCHIVED）。 */
    enum Fixture {
        PUBLISHED(ShiftScheduleStatus.PUBLISHED, true, false),
        COLLECTING(ShiftScheduleStatus.COLLECTING, false, false),
        DRAFT(ShiftScheduleStatus.DRAFT, false, true),
        ARCHIVED_UNPUBLISHED(ShiftScheduleStatus.ARCHIVED, false, true);

        final ShiftScheduleStatus status;
        final boolean published;
        final boolean hidden;

        Fixture(ShiftScheduleStatus status, boolean published, boolean hidden) {
            this.status = status;
            this.published = published;
            this.hidden = hidden;
        }
    }

    /**
     * 宛先の形。ACTOR = 操作者を指名（PENDING 以外では操作者が承諾者）、OTHER = 第三者 B1 を指名（B1 が承諾者）、
     * OPEN_CALL = 全体募集（B2 が承諾者）、SN_NULL = 宛先 null の SPECIFIC（B2 が承諾者＝是正前の既存データの形）。
     */
    enum Shape { ACTOR, OTHER, OPEN_CALL, SN_NULL }

    record Expect(int status, String code) {
        static final Expect NOT_FOUND = new Expect(404, "SHIFT_005");
        static final Expect FORBIDDEN = new Expect(403, "COMMON_002");
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private AuthTokenService authTokenService;
    @Autowired private RoleClaimResolver roleClaimResolver;
    @Autowired private StatusClaimResolver statusClaimResolver;
    @Autowired private TeamRepository teamRepository;
    @Autowired private ShiftScheduleRepository scheduleRepository;
    @Autowired private ShiftSlotRepository slotRepository;
    @Autowired private ShiftSwapRequestRepository swapRepository;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @Autowired private PlatformTransactionManager fixtureTransactionManager;
    @Autowired private ShiftSwapService swapService;
    @Autowired private ShiftManageAccessGate manageGate;
    @Autowired private AccessControlService accessControlService;
    @Autowired private UserStatusLookupService userStatusLookupService;
    @Autowired private NameResolverService nameResolverService;
    @Autowired private ScopeLifecycleLockService scopeLifecycleLockService;
    @Autowired private TeamWaiverScopeLifecycleQuery teamLifecycleQuery;
    @PersistenceContext private EntityManager em;

    private final Map<Actor, Long> actors = new EnumMap<>(Actor.class);
    private final Map<Fixture, Long> schedules = new EnumMap<>(Fixture.class);
    private Long bystander1;
    private Long bystander2;
    private TeamOrgFixtureHelper.CommittedTeam committedTeam;
    private Long teamId;
    private String teamSlug;
    private int slotSeq;
    /** 承認で受諾者 B1 が担当に入る枠の日付の通し番号（受諾者の担当どうしが時間で重ならないよう、他の枠と別に数える）。 */
    private int approvalSeq;

    @BeforeEach
    void setUp() {
        committedTeam = TeamOrgFixtureHelper.commitTeam(fixtureTransactionManager, em, "交代秘匿チーム");
        teamId = committedTeam.id();
        teamSlug = committedTeam.slug();
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_SHIFT_ENABLED");
        Long otherTeamId = saveTeam();
        for (Actor actor : Actor.values()) {
            actors.put(actor, newUser());
        }
        bystander1 = newUser();
        bystander2 = newUser();
        for (Long member : List.of(id(Actor.ADMIN), id(Actor.DEPUTY_WITH), id(Actor.DEPUTY_WITHOUT), id(Actor.MEMBER),
                id(Actor.REQUESTER), bystander1, bystander2)) {
            MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertMembership(em, id(Actor.SUPPORTER), ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, id(Actor.SUPPORTER_DEPUTY), ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, id(Actor.OTHER_ADMIN), ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, id(Actor.ADMIN), "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, id(Actor.DEPUTY_WITH), "DEPUTY_ADMIN", teamId, null);
        MembershipTestHelper.grantTeamDeputyPermission(em, id(Actor.DEPUTY_WITH), teamId, "MANAGE_SHIFTS");
        MembershipTestHelper.insertUserRole(em, id(Actor.DEPUTY_WITHOUT), "DEPUTY_ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, id(Actor.SUPPORTER_DEPUTY), "DEPUTY_ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, id(Actor.USER_ROLES_ONLY_ADMIN), "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, id(Actor.USER_ROLES_ONLY_DEPUTY), "DEPUTY_ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, id(Actor.OTHER_ADMIN), "ADMIN", otherTeamId, null);
        MembershipTestHelper.insertUserRole(em, id(Actor.SYSTEM_ADMIN), "SYSTEM_ADMIN", null, null);
        for (Fixture fixture : Fixture.values()) {
            schedules.put(fixture, scheduleRepository.save(ShiftScheduleEntity.builder()
                    .teamId(teamId).title("交代の秘匿 " + fixture)
                    .periodType(ShiftPeriodType.WEEKLY)
                    .startDate(LocalDate.of(2030, 1, 1)).endDate(LocalDate.of(2030, 1, 31))
                    .status(fixture.status)
                    .publishedAt(fixture.published ? LocalDateTime.of(2030, 1, 1, 9, 0) : null)
                    .createdBy(id(Actor.ADMIN)).build()).getId());
        }
        em.flush();
        em.clear();
        assertThat(swapRepository.findById(ABSENT_ID)).isEmpty();
    }

    @AfterTransaction
    void 機能フラグのキャッシュをrollback後に戻す() {
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
        if (committedTeam != null) {
            committedTeam.rollbackAndDelete(fixtureTransactionManager, em);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 期待表（確定仕様の区分 ①②。正当な操作者 ③ は下の個別テスト）
    // ═════════════════════════════════════════════════════════════════════

    /** 閲覧切替で管理者の形の閲覧者になる人（在籍し、user_roles が DEPUTY_ADMIN で MANAGE_SHIFTS が無い）。 */
    private static boolean toggleViewer(Actor actor) {
        return actor == Actor.DEPUTY_WITHOUT || actor == Actor.SUPPORTER_DEPUTY;
    }

    /** 申請者本人以外で、管理操作のできない人の取消の期待（区分 ①・②(a)）。 */
    static Expect expectedDeniedCancel(Actor actor, boolean toggle) {
        return toggleViewer(actor) && toggle ? Expect.FORBIDDEN : Expect.NOT_FOUND;
    }

    /** 管理操作のできない人の承認/却下の期待（区分 ①・②(a)・②(c)）。 */
    static Expect expectedDeniedResolve(Actor actor, boolean toggle) {
        if (actor == Actor.REQUESTER) {
            return Expect.FORBIDDEN;
        }
        return expectedDeniedCancel(actor, toggle);
    }

    private static final List<SwapRequestStatus> CANCEL_STATUSES =
            List.of(SwapRequestStatus.PENDING, SwapRequestStatus.ACCEPTED, SwapRequestStatus.CANCELLED);
    private static final List<SwapRequestStatus> RESOLVE_STATUSES =
            List.of(SwapRequestStatus.ACCEPTED, SwapRequestStatus.PENDING, SwapRequestStatus.APPROVED);

    // ═════════════════════════════════════════════════════════════════════
    // AC-1・2・5・6: 取消
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"MEMBER", "DEPUTY_WITHOUT", "SUPPORTER", "SUPPORTER_DEPUTY",
            "USER_ROLES_ONLY_ADMIN", "USER_ROLES_ONLY_DEPUTY", "OTHER_ADMIN", "OUTSIDER", "SYSTEM_ADMIN"})
    @DisplayName("AC-1・2・5: 閲覧切替 OFF で、申請者本人以外の閲覧できない人の取消は、親の状態 × 依頼の状態 × 宛先の形のすべてで不在と同一の 404 SHIFT_005、DB 不変")
    void 取消_閲覧できない人は不在と同一_切替OFF(Actor actor) throws Exception {
        assertCancelMatrix(actor, false);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"DEPUTY_WITHOUT", "SUPPORTER_DEPUTY", "MEMBER"})
    @DisplayName("AC-6（Q4）・AC-1: 閲覧切替 ON では、権限なし DEPUTY（と SUPPORTER/DEPUTY の食い違う人）の取消は 403 COMMON_002・DB 不変。一般メンバーは ON でも不在と同一の 404")
    void 取消_切替ON(Actor actor) throws Exception {
        setDeputyViewToggle(true);
        assertCancelMatrix(actor, true);
    }

    private void assertCancelMatrix(Actor actor, boolean toggle) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        Expect expect = expectedDeniedCancel(actor, toggle);
        MvcResult absent = perform(actor, cancel(ABSENT_ID));
        for (Fixture fixture : Fixture.values()) {
            for (SwapRequestStatus status : CANCEL_STATUSES) {
                for (Shape shape : Shape.values()) {
                    Long swapId = swap(fixture, shape, id(actor), status);
                    String label = "取消 " + actor + " × " + fixture + " × " + status + " × " + shape + " (toggle=" + toggle + ")";
                    assertDenied(softly, actor, cancel(swapId), absent, expect, label);
                }
            }
        }
        softly.assertAll();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-3・5・6・8: 承認/却下
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"MEMBER", "DEPUTY_WITHOUT", "SUPPORTER", "SUPPORTER_DEPUTY",
            "USER_ROLES_ONLY_ADMIN", "USER_ROLES_ONLY_DEPUTY", "OTHER_ADMIN", "OUTSIDER", "SYSTEM_ADMIN", "REQUESTER"})
    @DisplayName("AC-3・5・8: 閲覧切替 OFF で、管理操作のできない人の承認/却下（APPROVE・REJECT）は、閲覧できない人なら全代表で不在と同一の 404 SHIFT_005、依頼者本人は 403 COMMON_002。いずれも交代・枠・割当履歴は不変")
    void 承認却下_切替OFF(Actor actor) throws Exception {
        assertResolveMatrix(actor, false);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"DEPUTY_WITHOUT", "SUPPORTER_DEPUTY", "MEMBER"})
    @DisplayName("AC-6（Q4）・AC-3: 閲覧切替 ON では、権限なし DEPUTY（と SUPPORTER/DEPUTY の食い違う人）の承認/却下は 403 COMMON_002・DB 不変。一般メンバーは ON でも不在と同一の 404")
    void 承認却下_切替ON(Actor actor) throws Exception {
        setDeputyViewToggle(true);
        assertResolveMatrix(actor, true);
    }

    private void assertResolveMatrix(Actor actor, boolean toggle) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        Expect expect = expectedDeniedResolve(actor, toggle);
        for (String action : List.of("APPROVE", "REJECT")) {
            MvcResult absent = perform(actor, resolve(ABSENT_ID, action));
            for (Fixture fixture : Fixture.values()) {
                for (SwapRequestStatus status : RESOLVE_STATUSES) {
                    for (Shape shape : Shape.values()) {
                        Long swapId = swap(fixture, shape, id(actor), status);
                        String label = action + " " + actor + " × " + fixture + " × " + status + " × " + shape
                                + " (toggle=" + toggle + ")";
                        assertDenied(softly, actor, resolve(swapId, action), absent, expect, label);
                    }
                }
            }
        }
        softly.assertAll();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-4: 照会順序（状態の 409・action の 400 まで届かない）
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"MEMBER", "DEPUTY_WITHOUT", "SUPPORTER", "USER_ROLES_ONLY_ADMIN",
            "USER_ROLES_ONLY_DEPUTY"})
    @DisplayName("AC-4: 閲覧できない人は、状態違い（REJECTED・APPROVED の取消、REJECTED・CANCELLED の却下、PENDING・REJECTED の承認）でも 409 にならず、action の不正値（approve・HOLD）でも 400 にならず、不在と同一の 404。DB 不変")
    void 照会順序_状態とactionに届かない(Actor actor) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        MvcResult absentCancel = perform(actor, cancel(ABSENT_ID));
        for (Fixture fixture : List.of(Fixture.PUBLISHED, Fixture.DRAFT)) {
            for (SwapRequestStatus status : List.of(SwapRequestStatus.REJECTED, SwapRequestStatus.APPROVED)) {
                Long swapId = swap(fixture, Shape.OPEN_CALL, id(actor), status);
                assertDenied(softly, actor, cancel(swapId), absentCancel, Expect.NOT_FOUND,
                        "取消 " + actor + " × " + fixture + " × " + status);
            }
            for (String action : List.of("REJECT", "APPROVE")) {
                MvcResult absent = perform(actor, resolve(ABSENT_ID, action));
                for (SwapRequestStatus status : List.of(SwapRequestStatus.REJECTED, SwapRequestStatus.CANCELLED,
                        SwapRequestStatus.PENDING)) {
                    Long swapId = swap(fixture, Shape.OPEN_CALL, id(actor), status);
                    assertDenied(softly, actor, resolve(swapId, action), absent, Expect.NOT_FOUND,
                            action + " " + actor + " × " + fixture + " × " + status);
                }
            }
            for (String invalid : List.of("approve", "HOLD")) {
                Long swapId = swap(fixture, Shape.OPEN_CALL, id(actor), SwapRequestStatus.ACCEPTED);
                MvcResult absent = perform(actor, resolve(ABSENT_ID, invalid));
                softly.assertThat(absent.getResponse().getStatus()).as("前提: 不在の ID は action の検証より前に 404")
                        .isEqualTo(404);
                assertDenied(softly, actor, resolve(swapId, invalid), absent, Expect.NOT_FOUND,
                        "action=" + invalid + " " + actor + " × " + fixture);
            }
        }
        softly.assertAll();
    }

    @Test
    @DisplayName("AC-4 対照: 管理者は action の不正値で 400 COMMON_001、状態違いで 409 SHIFT_013（閲覧できない人の 404 との差は、正当な操作者にだけ届く業務上の応答）")
    void 照会順序の対照_管理者には業務上の応答が届く() throws Exception {
        Long accepted = swap(Fixture.PUBLISHED, Shape.OPEN_CALL, id(Actor.ADMIN), SwapRequestStatus.ACCEPTED);
        Map<String, String> before = snapshot();
        MvcResult invalid = perform(Actor.ADMIN, resolve(accepted, "HOLD"));
        assertThat(invalid.getResponse().getStatus()).as(body(invalid)).isEqualTo(400);
        assertThat(code(invalid)).isEqualTo("COMMON_001");
        assertThat(snapshot()).isEqualTo(before);
        Long rejected = swap(Fixture.PUBLISHED, Shape.OPEN_CALL, id(Actor.ADMIN), SwapRequestStatus.REJECTED);
        before = snapshot();
        MvcResult conflict = perform(Actor.ADMIN, resolve(rejected, "REJECT"));
        assertThat(conflict.getResponse().getStatus()).as(body(conflict)).isEqualTo(409);
        assertThat(code(conflict)).isEqualTo("SHIFT_013");
        assertThat(snapshot()).isEqualTo(before);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-7: 部長・権限あり副部長の正当な操作（変えない）
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"ADMIN", "DEPUTY_WITH"})
    @DisplayName("AC-7: 部長・権限あり副部長は、公開側・未公開とも PENDING を取り消せ（204・CANCELLED）、ACCEPTED を却下でき（200・REJECTED）、状態違いは 409 SHIFT_013 で DB 不変")
    void 管理者の取消と却下(Actor admin) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Fixture fixture : Fixture.values()) {
            Long pending = swap(fixture, Shape.OPEN_CALL, id(admin), SwapRequestStatus.PENDING);
            MvcResult cancelled = perform(admin, cancel(pending));
            softly.assertThat(cancelled.getResponse().getStatus()).as(admin + " 取消 " + fixture + ": " + body(cancelled))
                    .isEqualTo(204);
            softly.assertThat(reload(pending).getStatus()).as(admin + " 取消後 " + fixture)
                    .isEqualTo(SwapRequestStatus.CANCELLED);
            for (SwapRequestStatus status : List.of(SwapRequestStatus.ACCEPTED, SwapRequestStatus.CANCELLED)) {
                Long settled = swap(fixture, Shape.OPEN_CALL, id(admin), status);
                assertStatusWithoutMutation(softly, admin, cancel(settled), new Expect(409, "SHIFT_013"),
                        admin + " 取消 " + fixture + " × " + status);
            }
            Long accepted = swap(fixture, Shape.OPEN_CALL, id(admin), SwapRequestStatus.ACCEPTED);
            MvcResult rejected = perform(admin, resolve(accepted, "REJECT"));
            softly.assertThat(rejected.getResponse().getStatus()).as(admin + " 却下 " + fixture + ": " + body(rejected))
                    .isEqualTo(200);
            softly.assertThat(reload(accepted).getStatus()).as(admin + " 却下後 " + fixture)
                    .isEqualTo(SwapRequestStatus.REJECTED);
            for (SwapRequestStatus status : List.of(SwapRequestStatus.PENDING, SwapRequestStatus.APPROVED)) {
                Long settled = swap(fixture, Shape.OPEN_CALL, id(admin), status);
                assertStatusWithoutMutation(softly, admin, resolve(settled, "REJECT"), new Expect(409, "SHIFT_013"),
                        admin + " 却下 " + fixture + " × " + status);
            }
        }
        softly.assertAll();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"ADMIN", "DEPUTY_WITH"})
    @DisplayName("AC-7: 部長・権限あり副部長の承認は、PUBLISHED × ACCEPTED × 指名/全体募集の受諾で 200（担当が受諾者へ移る）、PUBLISHED 以外は 409 SHIFT_012、指名外の受諾は 403 COMMON_002、状態違いは 409 SHIFT_013。拒否は DB 不変")
    void 管理者の承認(Actor admin) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        Long slotId = newSlot(Fixture.PUBLISHED);
        Long approvable = save(slotId, Shape.OTHER, id(admin), SwapRequestStatus.ACCEPTED);
        MvcResult approved = perform(admin, resolve(approvable, "APPROVE"));
        softly.assertThat(approved.getResponse().getStatus()).as(admin + " 承認: " + body(approved)).isEqualTo(200);
        softly.assertThat(reload(approvable).getStatus()).isEqualTo(SwapRequestStatus.APPROVED);
        softly.assertThat(assignedOf(slotId)).as("担当が受諾者へ移る").isEqualTo("[" + bystander1 + "]");
        for (Fixture fixture : List.of(Fixture.COLLECTING, Fixture.DRAFT, Fixture.ARCHIVED_UNPUBLISHED)) {
            Long notPublished = swap(fixture, Shape.OTHER, id(admin), SwapRequestStatus.ACCEPTED);
            assertStatusWithoutMutation(softly, admin, resolve(notPublished, "APPROVE"), new Expect(409, "SHIFT_012"),
                    admin + " 承認 " + fixture);
        }
        Long notDesignated = swap(Fixture.PUBLISHED, Shape.SN_NULL, id(admin), SwapRequestStatus.ACCEPTED);
        assertStatusWithoutMutation(softly, admin, resolve(notDesignated, "APPROVE"), Expect.FORBIDDEN,
                admin + " 指名外の受諾の承認");
        for (SwapRequestStatus status : List.of(SwapRequestStatus.PENDING, SwapRequestStatus.APPROVED)) {
            Long settled = swap(Fixture.PUBLISHED, Shape.OTHER, id(admin), status);
            assertStatusWithoutMutation(softly, admin, resolve(settled, "APPROVE"), new Expect(409, "SHIFT_013"),
                    admin + " 承認 × " + status);
        }
        softly.assertAll();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-8: 依頼者本人の取消（変えない）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-8: 依頼者本人の取消は、公開側・未公開とも PENDING で 204（CANCELLED）、他の状態は 409 SHIFT_013 で DB 不変")
    void 本人の取消() throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Fixture fixture : Fixture.values()) {
            Long pending = swap(fixture, Shape.OPEN_CALL, id(Actor.REQUESTER), SwapRequestStatus.PENDING);
            MvcResult cancelled = perform(Actor.REQUESTER, cancel(pending));
            softly.assertThat(cancelled.getResponse().getStatus()).as("本人の取消 " + fixture + ": " + body(cancelled))
                    .isEqualTo(204);
            softly.assertThat(reload(pending).getStatus()).isEqualTo(SwapRequestStatus.CANCELLED);
            for (SwapRequestStatus status : List.of(SwapRequestStatus.ACCEPTED, SwapRequestStatus.CANCELLED)) {
                Long settled = swap(fixture, Shape.OPEN_CALL, id(Actor.REQUESTER), status);
                assertStatusWithoutMutation(softly, Actor.REQUESTER, cancel(settled), new Expect(409, "SHIFT_013"),
                        "本人の取消 " + fixture + " × " + status);
            }
        }
        softly.assertAll();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-9: 承諾の拒否応答（Q3 是。承諾の成功条件は変えない）
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"SUPPORTER", "SUPPORTER_DEPUTY", "USER_ROLES_ONLY_ADMIN",
            "USER_ROLES_ONLY_DEPUTY"})
    @DisplayName("AC-9: 閲覧切替 OFF で、SUPPORTER・元管理者（と SUPPORTER/DEPUTY の食い違う人）の承諾は、親の状態 × 依頼の状態 × 宛先の形（自分を指名・全体募集を含む）のすべてで不在と同一の 404 SHIFT_005、DB 不変")
    void 承諾_閲覧できないサポーターと元管理者は不在と同一(Actor actor) throws Exception {
        assertAcceptMatrix(actor, false, Expect.NOT_FOUND);
    }

    @Test
    @DisplayName("AC-9: 閲覧切替 ON で管理者の形で閲覧できる SUPPORTER/DEPUTY の食い違う人の承諾は、承諾の資格が無い（SUPPORTER）ので従来どおり 403 COMMON_002、DB 不変")
    void 承諾_管理者の形で閲覧できる食い違いの人は403() throws Exception {
        setDeputyViewToggle(true);
        assertAcceptMatrix(Actor.SUPPORTER_DEPUTY, true, Expect.FORBIDDEN);
    }

    private void assertAcceptMatrix(Actor actor, boolean toggle, Expect expect) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        MvcResult absent = perform(actor, accept(ABSENT_ID));
        for (Fixture fixture : Fixture.values()) {
            for (SwapRequestStatus status : List.of(SwapRequestStatus.PENDING, SwapRequestStatus.ACCEPTED)) {
                for (Shape shape : Shape.values()) {
                    Long swapId = swap(fixture, shape, id(actor), status);
                    String label = "承諾 " + actor + " × " + fixture + " × " + status + " × " + shape + " (toggle=" + toggle + ")";
                    assertDenied(softly, actor, accept(swapId), absent, expect, label);
                }
            }
        }
        softly.assertAll();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-11〜13: 認可より前に決まる応答
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-11: 未認証は取消・承認/却下・承諾とも、実在 ID と不在 ID で同じ 401（本文・Content-Type も同一）")
    void 未認証は実在と不在で同じ401() throws Exception {
        Long pending = swap(Fixture.PUBLISHED, Shape.OPEN_CALL, id(Actor.MEMBER), SwapRequestStatus.PENDING);
        Long accepted = swap(Fixture.DRAFT, Shape.OPEN_CALL, id(Actor.MEMBER), SwapRequestStatus.ACCEPTED);
        SoftAssertions softly = new SoftAssertions();
        Map<String, String> before = snapshot();
        List<List<MockHttpServletRequestBuilder>> pairs = List.of(
                List.of(cancel(pending), cancel(ABSENT_ID)),
                List.of(resolve(accepted, "REJECT"), resolve(ABSENT_ID, "REJECT")),
                List.of(accept(pending), accept(ABSENT_ID)));
        for (List<MockHttpServletRequestBuilder> pair : pairs) {
            MvcResult actual = mockMvc.perform(pair.get(0).header("Accept-Language", "ja")).andReturn();
            MvcResult absent = mockMvc.perform(pair.get(1).header("Accept-Language", "ja")).andReturn();
            softly.assertThat(actual.getResponse().getStatus()).as("未認証").isEqualTo(401);
            assertSameAsAbsent(softly, actual, absent, "未認証");
        }
        softly.assertThat(snapshot()).isEqualTo(before);
        softly.assertAll();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"MEMBER", "SUPPORTER", "USER_ROLES_ONLY_ADMIN"})
    @DisplayName("AC-12: ID が 0・-1・Long.MAX_VALUE の取消・承認/却下・承諾は、一般メンバー・SUPPORTER・元管理者でも不在と同じ 404。数値でない ID は 400")
    void 境界のIDは不在と同じ(Actor actor) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        MvcResult absentCancel = perform(actor, cancel(999_999_999L));
        MvcResult absentResolve = perform(actor, resolve(999_999_999L, "REJECT"));
        MvcResult absentAccept = perform(actor, accept(999_999_999L));
        for (Long boundary : List.of(0L, -1L, Long.MAX_VALUE)) {
            assertSameAsAbsent(softly, perform(actor, cancel(boundary)), absentCancel, "取消 " + boundary);
            assertSameAsAbsent(softly, perform(actor, resolve(boundary, "REJECT")), absentResolve, "却下 " + boundary);
            assertSameAsAbsent(softly, perform(actor, accept(boundary)), absentAccept, "承諾 " + boundary);
        }
        softly.assertThat(absentCancel.getResponse().getStatus()).isEqualTo(404);
        softly.assertThat(perform(actor, delete(SWAPS + "/{id}", "abc")).getResponse().getStatus())
                .as("数値でない ID の取消").isEqualTo(400);
        softly.assertThat(perform(actor, post(SWAPS + "/{id}/accept", "abc")).getResponse().getStatus())
                .as("数値でない ID の承諾").isEqualTo(400);
        softly.assertAll();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"MEMBER", "SUPPORTER", "ADMIN"})
    @DisplayName("AC-13: resolve の本文の検証違反（未知の項目・action 欠落）は、実在・不在とも同じ 400 COMMON_001（Facade より前）")
    void 本文の検証違反は実在と不在で同じ400(Actor actor) throws Exception {
        Long accepted = swap(Fixture.PUBLISHED, Shape.OPEN_CALL, id(actor), SwapRequestStatus.ACCEPTED);
        SoftAssertions softly = new SoftAssertions();
        Map<String, String> before = snapshot();
        for (String json : List.of("{\"action\":\"REJECT\",\"unknownField\":1}", "{\"adminNote\":\"x\"}")) {
            MvcResult actual = perform(actor, rawResolve(accepted, json));
            MvcResult absent = perform(actor, rawResolve(ABSENT_ID, json));
            softly.assertThat(actual.getResponse().getStatus()).as(actor + " " + json + ": " + body(actual))
                    .isEqualTo(400);
            softly.assertThat(code(actual)).as(actor + " " + json).isEqualTo("COMMON_001");
            assertSameAsAbsent(softly, actual, absent, actor + " " + json);
        }
        softly.assertThat(snapshot()).isEqualTo(before);
        softly.assertAll();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-16【新規測定】: 照会本数と scope 解決の回数（是正前の main で基準値を取る）
    // ═════════════════════════════════════════════════════════════════════

    /** 測る EP。 */
    enum Ep { CANCEL, REJECT, APPROVE, ACCEPT }

    /**
     * 是正前の main（{@code 261cbc9a97}）で、この fixture・この測り方で実測した SQL 本数（Hibernate の prepare 数）の基準値。
     * キーは「EP 主体 親 切替」、行末の注記は是正前の応答（OK＝成功、他はエラーコード）。是正後も同じ条件で測り、各主体で基準値以下であることを確かめる（陣立て書 AC-16・§3.5:
     * 「許可経路は同数以下・拒否経路は同数以下」は目標。増える主体があれば理由を書いて裁可を仰ぐ）。
     */
    static final Map<String, Long> SQL_BASELINE = Map.ofEntries(
            Map.entry("ACCEPT ADMIN DRAFT OFF", 13L), // OK
            Map.entry("ACCEPT ADMIN PUBLISHED OFF", 6L), // OK
            Map.entry("ACCEPT DEPUTY_WITH DRAFT OFF", 14L), // OK
            Map.entry("ACCEPT DEPUTY_WITH PUBLISHED OFF", 6L), // OK
            Map.entry("ACCEPT DEPUTY_WITHOUT DRAFT OFF", 15L), // SHIFT_005
            Map.entry("ACCEPT DEPUTY_WITHOUT DRAFT ON", 13L), // OK
            Map.entry("ACCEPT DEPUTY_WITHOUT PUBLISHED OFF", 6L), // OK
            Map.entry("ACCEPT DEPUTY_WITHOUT PUBLISHED ON", 6L), // OK
            Map.entry("ACCEPT MEMBER DRAFT OFF", 8L), // SHIFT_005
            Map.entry("ACCEPT MEMBER PUBLISHED OFF", 6L), // OK
            Map.entry("ACCEPT SUPPORTER DRAFT OFF", 8L), // COMMON_002
            Map.entry("ACCEPT SUPPORTER PUBLISHED OFF", 6L), // COMMON_002
            Map.entry("ACCEPT USER_ROLES_ONLY_ADMIN DRAFT OFF", 11L), // COMMON_002
            Map.entry("ACCEPT USER_ROLES_ONLY_ADMIN PUBLISHED OFF", 8L), // COMMON_002
            Map.entry("APPROVE ADMIN DRAFT OFF", 24L), // SHIFT_012
            Map.entry("APPROVE ADMIN PUBLISHED OFF", 26L), // OK
            Map.entry("APPROVE DEPUTY_WITH DRAFT OFF", 25L), // SHIFT_012
            Map.entry("APPROVE DEPUTY_WITH PUBLISHED OFF", 27L), // OK
            Map.entry("APPROVE DEPUTY_WITHOUT DRAFT OFF", 16L), // SHIFT_005
            Map.entry("APPROVE DEPUTY_WITHOUT DRAFT ON", 15L), // COMMON_002
            Map.entry("APPROVE DEPUTY_WITHOUT PUBLISHED OFF", 10L), // COMMON_002
            Map.entry("APPROVE DEPUTY_WITHOUT PUBLISHED ON", 10L), // COMMON_002
            Map.entry("APPROVE MEMBER DRAFT OFF", 9L), // SHIFT_005
            Map.entry("APPROVE MEMBER PUBLISHED OFF", 9L), // COMMON_002
            Map.entry("APPROVE SUPPORTER DRAFT OFF", 11L), // COMMON_002
            Map.entry("APPROVE SUPPORTER PUBLISHED OFF", 9L), // COMMON_002
            Map.entry("APPROVE USER_ROLES_ONLY_ADMIN DRAFT OFF", 12L), // COMMON_002
            Map.entry("APPROVE USER_ROLES_ONLY_ADMIN PUBLISHED OFF", 11L), // COMMON_002
            Map.entry("CANCEL ADMIN DRAFT OFF", 12L), // OK
            Map.entry("CANCEL ADMIN PUBLISHED OFF", 8L), // OK
            Map.entry("CANCEL DEPUTY_WITH DRAFT OFF", 13L), // OK
            Map.entry("CANCEL DEPUTY_WITH PUBLISHED OFF", 9L), // OK
            Map.entry("CANCEL DEPUTY_WITHOUT DRAFT OFF", 15L), // SHIFT_005
            Map.entry("CANCEL DEPUTY_WITHOUT DRAFT ON", 14L), // COMMON_002
            Map.entry("CANCEL DEPUTY_WITHOUT PUBLISHED OFF", 9L), // COMMON_002
            Map.entry("CANCEL DEPUTY_WITHOUT PUBLISHED ON", 9L), // COMMON_002
            Map.entry("CANCEL MEMBER DRAFT OFF", 8L), // SHIFT_005
            Map.entry("CANCEL MEMBER PUBLISHED OFF", 8L), // COMMON_002
            Map.entry("CANCEL SUPPORTER DRAFT OFF", 10L), // COMMON_002
            Map.entry("CANCEL SUPPORTER PUBLISHED OFF", 8L), // COMMON_002
            Map.entry("CANCEL USER_ROLES_ONLY_ADMIN DRAFT OFF", 11L), // COMMON_002
            Map.entry("CANCEL USER_ROLES_ONLY_ADMIN PUBLISHED OFF", 10L), // COMMON_002
            Map.entry("REJECT ADMIN DRAFT OFF", 17L), // OK
            Map.entry("REJECT ADMIN PUBLISHED OFF", 13L), // OK
            Map.entry("REJECT DEPUTY_WITH DRAFT OFF", 18L), // OK
            Map.entry("REJECT DEPUTY_WITH PUBLISHED OFF", 14L), // OK
            Map.entry("REJECT DEPUTY_WITHOUT DRAFT OFF", 16L), // SHIFT_005
            Map.entry("REJECT DEPUTY_WITHOUT DRAFT ON", 15L), // COMMON_002
            Map.entry("REJECT DEPUTY_WITHOUT PUBLISHED OFF", 10L), // COMMON_002
            Map.entry("REJECT DEPUTY_WITHOUT PUBLISHED ON", 10L), // COMMON_002
            Map.entry("REJECT MEMBER DRAFT OFF", 9L), // SHIFT_005
            Map.entry("REJECT MEMBER PUBLISHED OFF", 9L), // COMMON_002
            Map.entry("REJECT SUPPORTER DRAFT OFF", 11L), // COMMON_002
            Map.entry("REJECT SUPPORTER PUBLISHED OFF", 9L), // COMMON_002
            Map.entry("REJECT USER_ROLES_ONLY_ADMIN DRAFT OFF", 12L), // COMMON_002
            Map.entry("REJECT USER_ROLES_ONLY_ADMIN PUBLISHED OFF", 11L) // COMMON_002
    );

    @Test
    @DisplayName("AC-16（新規測定）: 取消・承認/却下・承諾の Facade の SQL 本数（暖機 1 回のあと）と scope 解決の呼び出し回数を、公開・未公開 × 主体ごとに測る。scope 解決は各 EP で 1 回、SQL 本数は基準値以下")
    void 照会本数とscope解決の回数() throws Exception {
        Map<String, String> measured = new TreeMap<>();
        SoftAssertions softly = new SoftAssertions();
        for (boolean toggle : List.of(false, true)) {
            if (toggle) {
                setDeputyViewToggle(true);
            }
            List<Actor> subjects = toggle ? List.of(Actor.DEPUTY_WITHOUT)
                    : List.of(Actor.ADMIN, Actor.DEPUTY_WITH, Actor.DEPUTY_WITHOUT, Actor.MEMBER, Actor.SUPPORTER,
                    Actor.USER_ROLES_ONLY_ADMIN);
            for (Actor actor : subjects) {
                for (Fixture fixture : List.of(Fixture.PUBLISHED, Fixture.DRAFT)) {
                    for (Ep ep : Ep.values()) {
                        String key = ep + " " + actor + " " + fixture + " " + (toggle ? "ON" : "OFF");
                        Measurement m = measure(ep, actor, fixture);
                        measured.put(key, "sql=" + m.sql() + " scope=" + m.scopeCalls() + " outcome=" + m.outcome());
                        softly.assertThat(m.scopeCalls()).as(key + " scope 解決は 1 回").isEqualTo(1);
                        Long baseline = SQL_BASELINE.get(key);
                        if (baseline != null) {
                            softly.assertThat(m.sql()).as(key + " SQL 本数は是正前の基準値以下").isLessThanOrEqualTo(baseline);
                        }
                    }
                }
            }
        }
        measured.forEach((key, value) -> System.out.println("[AC-16] " + key + " " + value));
        softly.assertAll();
    }

    record Measurement(long sql, int scopeCalls, String outcome) {
    }

    /** 1 回暖機してから、同じ形の別の依頼で Facade を 1 回呼んで測る（例外は応答として記録する）。 */
    private Measurement measure(Ep ep, Actor actor, Fixture fixture) {
        ShiftSwapService target = AopTestUtils.getUltimateTargetObject(swapService);
        ShiftSwapService spied = Mockito.mock(ShiftSwapService.class,
                Mockito.withSettings().spiedInstance(target).defaultAnswer(Mockito.CALLS_REAL_METHODS));
        ShiftSwapFacade facade = new ShiftSwapFacade(spied, manageGate, accessControlService, userStatusLookupService,
                nameResolverService, scopeLifecycleLockService, teamLifecycleQuery);
        invoke(facade, ep, actor, measuredSwap(ep, fixture, actor));
        Long swapId = measuredSwap(ep, fixture, actor);
        em.flush();
        em.clear();
        Mockito.clearInvocations(spied);
        Statistics statistics = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();
        String outcome = invoke(facade, ep, actor, swapId);
        long sql = statistics.getPrepareStatementCount();
        int scopeCalls = (int) Mockito.mockingDetails(spied).getInvocations().stream()
                .filter(invocation -> List.of("resolveSwapScope", "resolveCancelScope")
                        .contains(invocation.getMethod().getName()))
                .count();
        return new Measurement(sql, scopeCalls, outcome);
    }

    private Long measuredSwap(Ep ep, Fixture fixture, Actor actor) {
        return switch (ep) {
            case CANCEL -> swap(fixture, Shape.OPEN_CALL, id(actor), SwapRequestStatus.PENDING);
            case REJECT -> swap(fixture, Shape.OPEN_CALL, id(actor), SwapRequestStatus.ACCEPTED);
            case APPROVE -> save(newApprovalSlot(fixture), Shape.OTHER, id(actor), SwapRequestStatus.ACCEPTED);
            case ACCEPT -> swap(fixture, Shape.OPEN_CALL, id(actor), SwapRequestStatus.PENDING);
        };
    }

    private String invoke(ShiftSwapFacade facade, Ep ep, Actor actor, Long swapId) {
        try {
            switch (ep) {
                case CANCEL -> facade.cancelSwapRequest(swapId, id(actor));
                case REJECT -> facade.resolveSwapRequest(swapId, new ResolveSwapRequestRequest("REJECT", null), id(actor));
                case APPROVE -> facade.resolveSwapRequest(swapId, new ResolveSwapRequestRequest("APPROVE", null), id(actor));
                case ACCEPT -> facade.acceptSwapRequest(swapId, id(actor));
                default -> throw new IllegalStateException(ep.name());
            }
            return "OK";
        } catch (BusinessException e) {
            return e.getErrorCode().getCode();
        }
    }

    /** 承認で受諾者 B1 が入る枠（日付を承認ごとに変え、受諾者の担当どうしを時間で重ねない）。 */
    private Long newApprovalSlot(Fixture fixture) {
        approvalSeq++;
        return slotRepository.save(ShiftSlotEntity.builder().scheduleId(schedules.get(fixture))
                .slotDate(LocalDate.of(2030, 1, 1).plusDays(approvalSeq % 31))
                .startTime(LocalTime.of(approvalSeq / 31 % 2 == 0 ? 0 : 12, 0))
                .endTime(LocalTime.of(approvalSeq / 31 % 2 == 0 ? 11 : 23, 0))
                .requiredCount(2).assignedUserIds("[" + id(Actor.REQUESTER) + "]").build()).getId();
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /** 拒否の確認: status・code、DB（交代・枠・割当履歴の全列と件数）不変、404 なら不在と status・本文・Content-Type が一致。 */
    private void assertDenied(SoftAssertions softly, Actor actor, MockHttpServletRequestBuilder request, MvcResult absent,
                              Expect expect, String label) throws Exception {
        Map<String, String> before = snapshot();
        MvcResult actual = perform(actor, request);
        softly.assertThat(actual.getResponse().getStatus()).as(label + " status: " + body(actual))
                .isEqualTo(expect.status());
        softly.assertThat(code(actual)).as(label + " code").isEqualTo(expect.code());
        softly.assertThat(snapshot()).as(label + " 拒否は DB を変えない").isEqualTo(before);
        if (expect.status() == 404) {
            assertSameAsAbsent(softly, actual, absent, label);
        }
    }

    private void assertStatusWithoutMutation(SoftAssertions softly, Actor actor, MockHttpServletRequestBuilder request,
                                             Expect expect, String label) throws Exception {
        Map<String, String> before = snapshot();
        MvcResult actual = perform(actor, request);
        softly.assertThat(actual.getResponse().getStatus()).as(label + ": " + body(actual)).isEqualTo(expect.status());
        softly.assertThat(code(actual)).as(label + " code").isEqualTo(expect.code());
        softly.assertThat(snapshot()).as(label + " DB 不変").isEqualTo(before);
    }

    private static void assertSameAsAbsent(SoftAssertions softly, MvcResult actual, MvcResult absent, String label)
            throws Exception {
        softly.assertThat(actual.getResponse().getStatus()).as(label + " status = 不在").isEqualTo(
                absent.getResponse().getStatus());
        softly.assertThat(body(actual)).as(label + " 本文 = 不在").isEqualTo(body(absent));
        softly.assertThat(actual.getResponse().getContentType()).as(label + " Content-Type = 不在")
                .isEqualTo(absent.getResponse().getContentType());
    }

    /** 申請者 REQUESTER の依頼。宛先は {@code shape} を {@code actorId} から見た形、PENDING 以外は承諾者つき。 */
    private Long swap(Fixture fixture, Shape shape, Long actorId, SwapRequestStatus status) {
        return save(newSlot(fixture), shape, actorId, status);
    }

    private Long save(Long slotId, Shape shape, Long actorId, SwapRequestStatus status) {
        boolean flag = shape == Shape.OPEN_CALL;
        String mode = flag ? "OPEN_CALL" : "SPECIFIC";
        String targets = switch (shape) {
            case ACTOR -> "[" + actorId + "]";
            case OTHER -> "[" + bystander1 + "]";
            case OPEN_CALL, SN_NULL -> null;
        };
        Long accepter = status == SwapRequestStatus.PENDING ? null : switch (shape) {
            case ACTOR -> actorId;
            case OTHER -> bystander1;
            case OPEN_CALL, SN_NULL -> bystander2;
        };
        Long id = swapRepository.save(ShiftSwapRequestEntity.builder()
                .slotId(slotId).requesterId(id(Actor.REQUESTER)).accepterId(accepter).status(status)
                .reason("交代の秘匿の試練 " + shape).isOpenCall(flag).recipientMode(mode)
                .targetUserIds(targets).build()).getId();
        em.flush();
        return id;
    }

    /** 枠は依頼ごとに別日にする（承認で担当が移っても他の枠と時間が重ならない）。 */
    private Long newSlot(Fixture fixture) {
        slotSeq++;
        return slotRepository.save(ShiftSlotEntity.builder().scheduleId(schedules.get(fixture))
                .slotDate(LocalDate.of(2030, 1, 1).plusDays(slotSeq % 28))
                .startTime(LocalTime.of(9, 0)).endTime(LocalTime.of(18, 0))
                .requiredCount(2).assignedUserIds("[" + id(Actor.REQUESTER) + "]").build()).getId();
    }

    private ShiftSwapRequestEntity reload(Long swapId) {
        em.flush();
        em.clear();
        return swapRepository.findById(swapId).orElseThrow();
    }

    private String assignedOf(Long slotId) {
        em.flush();
        em.clear();
        return ((String) em.createNativeQuery("SELECT assigned_user_ids FROM shift_slots WHERE id = :id")
                .setParameter("id", slotId).getSingleResult()).replace(" ", "");
    }

    private static MockHttpServletRequestBuilder cancel(Long swapId) {
        return delete(SWAPS + "/{id}", swapId);
    }

    private static MockHttpServletRequestBuilder accept(Long swapId) {
        return post(SWAPS + "/{id}/accept", swapId);
    }

    private MockHttpServletRequestBuilder resolve(Long swapId, String action) throws Exception {
        return rawResolve(swapId, objectMapper.writeValueAsString(Map.of("action", action, "adminNote", "試練")));
    }

    private static MockHttpServletRequestBuilder rawResolve(Long swapId, String json) {
        return post(SWAPS + "/{id}/resolve", swapId).contentType(MediaType.APPLICATION_JSON).content(json);
    }

    /** 本チームのシフト表配下の行（枠・交代・割当履歴）を全列そのまま文字列にする（拒否で 1 列でも変われば差が出る）。 */
    private Map<String, String> snapshot() {
        em.flush();
        em.clear();
        Map<String, String> result = new LinkedHashMap<>();
        String teamSlots = "SELECT sl.id FROM shift_slots sl JOIN shift_schedules s ON s.id = sl.schedule_id "
                + "WHERE s.team_id = :tid";
        result.put("shift_slots", rows("SELECT * FROM shift_slots WHERE schedule_id IN "
                + "(SELECT id FROM shift_schedules WHERE team_id = :tid) ORDER BY id"));
        result.put("shift_swap_requests", rows("SELECT * FROM shift_swap_requests WHERE slot_id IN ("
                + teamSlots + ") ORDER BY id"));
        result.put("shift_assignments", rows("SELECT * FROM shift_assignments WHERE slot_id IN ("
                + teamSlots + ") ORDER BY id"));
        result.put("shift_swap_requests_total", String.valueOf(swapRepository.count()));
        return result;
    }

    private String rows(String sql) {
        @SuppressWarnings("unchecked")
        List<Object> rows = em.createNativeQuery(sql).setParameter("tid", teamId).getResultList();
        return rows.stream().map(r -> r instanceof Object[] cols ? Arrays.deepToString(cols) : String.valueOf(r))
                .toList().toString();
    }

    private void setDeputyViewToggle(boolean enabled) throws Exception {
        MvcResult result = perform(Actor.ADMIN, patch("/api/v1/teams/{slug}/shift-settings", teamSlug)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("deputyShiftViewEnabled", enabled))));
        assertThat(result.getResponse().getStatus()).as("閲覧切替の設定（前提）: " + body(result)).isEqualTo(200);
    }

    private Long newUser() {
        long id = UUID.randomUUID().getMostSignificantBits() & Long.MAX_VALUE;
        MembershipTestHelper.insertActiveUser(em, id);
        return id;
    }

    private Long saveTeam() {
        return teamRepository.saveAndFlush(TeamEntity.builder()
                .name("交代秘匿の他チーム").slug("swcon-" + UUID.randomUUID().toString().substring(0, 20))
                .template("sports").visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(true).build()).getId();
    }

    private Long id(Actor actor) {
        return actors.get(actor);
    }

    private MvcResult perform(Actor actor, MockHttpServletRequestBuilder builder) throws Exception {
        Long userId = id(actor);
        return mockMvc.perform(builder.header("Authorization", "Bearer " + authTokenService.issueAccessToken(userId,
                        roleClaimResolver.resolveRoles(userId), statusClaimResolver.isPendingParentalConsent(userId)))
                .header("Accept-Language", "ja")).andReturn();
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String code(MvcResult result) throws Exception {
        String text = body(result);
        if (text.isBlank()) {
            return null;
        }
        JsonNode error = objectMapper.readTree(text).get("error");
        return error == null ? null : error.get("code").asText();
    }
}
