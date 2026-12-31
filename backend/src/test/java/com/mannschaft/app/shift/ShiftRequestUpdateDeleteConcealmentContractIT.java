package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.RoleClaimResolver;
import com.mannschaft.app.auth.service.StatusClaimResolver;
import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.shift.dto.UpdateShiftRequestRequest;
import com.mannschaft.app.shift.entity.ShiftRequestEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.event.ShiftRequestAdminInputEvent;
import com.mannschaft.app.shift.repository.ShiftRequestRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.service.ShiftManageAccessGate;
import com.mannschaft.app.shift.service.ShiftRequestAdminInputService;
import com.mannschaft.app.shift.service.ShiftRequestFacade;
import com.mannschaft.app.shift.service.ShiftRequestService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.repository.TeamRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.assertj.core.api.SoftAssertions;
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
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * CMP-261229-1304（試練）: シフト希望の他人の更新・削除で、希望を閲覧できない人には不在の希望と同一の応答を返す。
 *
 * <p>是正前は、持ち主本人以外の更新（{@code PATCH /api/v1/shifts/requests/{id}}）・削除（{@code DELETE …/{id}}）を拒否するとき、
 * 同じチームの所属者（一般メンバー・閲覧切替 OFF の権限なし DEPUTY_ADMIN・SUPPORTER・user_roles にだけ ADMIN／DEPUTY_ADMIN が残る
 * 元管理者）に 403 {@code COMMON_002}、不在の ID に 404 {@code SHIFT_003} を返していた（{@code ShiftManageAccessGate#denial}）。
 * 希望 ID は連番なので、自分の希望 ID の前後を叩くだけで他人の希望の実在（提出・取り下げの時期）が割れた。</p>
 *
 * <p>本 IT が固定する受け入れ条件（陣立て書 CMP-261229-1304 第 2 版の「確定仕様の区分」と AC。マスター裁定 2026-12-31 Q1・Q2、
 * 1608 に倣う点〔403 を残すのは閲覧切替 ON の権限なし副部長だけ・元部長は 404・門は状態確認より前・SQL は増やさない〕）:</p>
 * <ul>
 *   <li>① 持ち主本人以外で、他人の希望を管理者の形で閲覧できない人（一般メンバー・閲覧切替 OFF の権限なし DEPUTY_ADMIN〔空の権限グループ、
 *       他チームでだけ権限のある人を含む〕・SUPPORTER・memberships が SUPPORTER で user_roles が DEPUTY の食い違う人〔切替 OFF〕・
 *       元部長・元副部長・他チームの管理者・部外者・チームロールの無い SYSTEM_ADMIN）は、不在の ID と status・本文 JSON 全体・Content-Type
 *       まで同一の 404 {@code SHIFT_003}。親の状態・希望の形（本人入力・管理者入力の印つき）・状態の 409・期限の 409・preference の 400
 *       に依らず、DB（{@code shift_requests} の全列と件数・{@code audit_logs} の件数・管理者入力の通知のイベント）は変わらない
 *       （AC-1〜4・AC-11a）。</li>
 *   <li>② 403 {@code COMMON_002} を残すのは、閲覧切替 ON の権限なし DEPUTY_ADMIN（と食い違う人）だけ（AC-5・AC-11b）。</li>
 *   <li>③ 正当な操作者（部長・権限あり副部長の管理者入力、持ち主本人）の業務上の応答は変えない（AC-6・AC-7。本人の DELETE が状態を
 *       見ないのは Q1 で別 CMP）。④ 論理削除済みの希望は全主体 404（AC-8）。⑤ 未認証 401・形式違反 400 は認可より前（AC-9）。
 *       ⑥ 閲覧（一覧・サマリー・自分の一覧）は変えない（AC-10）。⑦ 照会本数は是正前以下（AC-13）。</li>
 * </ul>
 *
 * <h2>5 類型と AC の対応</h2>
 * <pre>
 * 空・境界   : ID 0・-1・Long.MAX_VALUE、数値でない ID、本文の欠落・未知の項目・200 字超（AC-9）、論理削除済み（AC-8）
 * 途中失敗   : 拒否で DB・監査・通知が一切変わらないこと（全 AC のスナップショット）。判定から保存までの消失は K1
 *              （ShiftRequestPositionFacadeRaceAndQueryIT。AC-12。保証範囲は K1 の 8 ケース）
 * 認可       : 主体 × 親の状態 × 希望の形 × 切替（AC-1〜8・AC-11）、照会順序（AC-3）
 * 性能       : scope 解決 1 回、SQL 本数は是正前の基準値以下（AC-13）
 * 互換       : 正当な操作者の応答（AC-6・AC-7）、閲覧（AC-10）
 * </pre>
 *
 * <p>実 JWT・実 Security フィルタ・実 Facade/Service・Testcontainers MySQL を通す。fixture はテスト TX 内で作って rollback する
 * （チーム行だけは独立した照会が読むので先に commit し、後で消す）。rollback するので AFTER_COMMIT の通知は起きない。
 * 管理者入力の通知は、その元になる {@link ShiftRequestAdminInputEvent} の発行を {@link RecordApplicationEvents} で数えて代える
 * （commit して実際の通知行まで見るのは {@code ShiftRequestAdminInputNotificationIT}）。</p>
 */
@AutoConfigureMockMvc(print = MockMvcPrint.NONE, addFilters = true)
@Transactional
@RecordApplicationEvents
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261229-1304: シフト希望の他人の更新・削除で、閲覧できない人には不在と同一の 404（実Security）")
class ShiftRequestUpdateDeleteConcealmentContractIT extends AbstractMySqlIntegrationTest {

    private static final String REQUESTS = "/api/v1/shifts/requests";
    private static final long ABSENT_ID = Long.MAX_VALUE;

    enum Actor {
        /** 部長（在籍＋user_roles ADMIN）。 */
        ADMIN,
        /** シフト管理の権限ありの副部長（在籍＋DEPUTY_ADMIN＋MANAGE_SHIFTS）。 */
        DEPUTY_WITH,
        /** シフト管理の権限なしの副部長（権限グループ無し）。 */
        DEPUTY_WITHOUT,
        /** 権限が空の権限グループだけを持つ副部長。 */
        DEPUTY_EMPTY_GROUP,
        /** このチームでは権限なし、他チームでだけ MANAGE_SHIFTS を持つ副部長。 */
        CROSS_DEPUTY,
        /** 一般の部員（田中さん）。 */
        MEMBER,
        /** 一般の部員（鈴木さん）。 */
        MEMBER2,
        /** 公開チームのサポーター。 */
        SUPPORTER,
        /** memberships は SUPPORTER、user_roles は DEPUTY_ADMIN の食い違う人（AC-11）。 */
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
        /** 希望の持ち主の山田さん。 */
        OWNER
    }

    /** 親のシフト表。{@code representative} は陣立て書 §4 の代表 5 種。 */
    enum Fixture {
        COLLECTING(ShiftScheduleStatus.COLLECTING, false, true, true),
        ADJUSTING(ShiftScheduleStatus.ADJUSTING, false, false, true),
        PUBLISHED(ShiftScheduleStatus.PUBLISHED, true, false, true),
        DRAFT(ShiftScheduleStatus.DRAFT, false, false, true),
        ARCHIVED_UNPUBLISHED(ShiftScheduleStatus.ARCHIVED, false, false, true),
        /** 提出期限の過ぎた COLLECTING（AC-3・AC-6・AC-7）。 */
        COLLECTING_PAST(ShiftScheduleStatus.COLLECTING, false, false, false);

        final ShiftScheduleStatus status;
        final boolean published;
        final boolean beforeDeadline;
        final boolean representative;

        Fixture(ShiftScheduleStatus status, boolean published, boolean beforeDeadline, boolean representative) {
            this.status = status;
            this.published = published;
            this.beforeDeadline = beforeDeadline;
            this.representative = representative;
        }

        static List<Fixture> representatives() {
            return Arrays.stream(values()).filter(f -> f.representative).toList();
        }
    }

    /** 希望の形。SELF = 本人入力、ADMIN_MARKED = 部長の管理者入力の印つき。 */
    enum Shape { SELF, ADMIN_MARKED }

    /** 操作。 */
    enum Op { PATCH, DELETE }

    record Expect(int status, String code) {
        static final Expect NOT_FOUND = new Expect(404, "SHIFT_003");
        static final Expect FORBIDDEN = new Expect(403, "COMMON_002");
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private AuthTokenService authTokenService;
    @Autowired private RoleClaimResolver roleClaimResolver;
    @Autowired private StatusClaimResolver statusClaimResolver;
    @Autowired private TeamRepository teamRepository;
    @Autowired private ShiftScheduleRepository scheduleRepository;
    @Autowired private ShiftRequestRepository requestRepository;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @Autowired private PlatformTransactionManager fixtureTransactionManager;
    @Autowired private ShiftRequestService requestService;
    @Autowired private ShiftRequestAdminInputService adminInputService;
    @Autowired private ShiftManageAccessGate manageGate;
    @Autowired private RoleService roleService;
    @Autowired private AccessControlService accessControlService;
    @Autowired private UserStatusLookupService userStatusLookupService;
    @Autowired private AuditLogService auditLogService;
    @Autowired private ApplicationEvents applicationEvents;
    @PersistenceContext private EntityManager em;

    private final Map<Actor, Long> actors = new EnumMap<>(Actor.class);
    private final Map<Fixture, Long> schedules = new EnumMap<>(Fixture.class);
    /** 非公開チーム（MEMBERS_AND_ABOVE）の COLLECTING（AC-11）。 */
    private Long privateScheduleId;
    /** 論理削除済みの親（AC-8）。 */
    private Long deletedParentScheduleId;
    private TeamOrgFixtureHelper.CommittedTeam committedTeam;
    private TeamOrgFixtureHelper.CommittedTeam committedPrivateTeam;
    private Long teamId;
    private String teamSlug;
    private Long privateTeamId;
    private String privateTeamSlug;
    private int dateSeq;

    @BeforeEach
    void setUp() {
        committedTeam = TeamOrgFixtureHelper.commitTeam(fixtureTransactionManager, em, "希望秘匿チーム");
        teamId = committedTeam.id();
        teamSlug = committedTeam.slug();
        committedPrivateTeam = commitMembersOnlyTeam("希望秘匿の非公開チーム");
        privateTeamId = committedPrivateTeam.id();
        privateTeamSlug = committedPrivateTeam.slug();
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_SHIFT_ENABLED");
        Long otherTeamId = saveTeam();
        for (Actor actor : Actor.values()) {
            actors.put(actor, newUser());
        }
        for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_WITH, Actor.DEPUTY_WITHOUT, Actor.DEPUTY_EMPTY_GROUP,
                Actor.CROSS_DEPUTY, Actor.MEMBER, Actor.MEMBER2, Actor.OWNER)) {
            MembershipTestHelper.insertMembership(em, id(actor), ScopeType.TEAM, teamId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertMembership(em, id(Actor.SUPPORTER), ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, id(Actor.SUPPORTER_DEPUTY), ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertUserRole(em, id(Actor.ADMIN), "ADMIN", teamId, null);
        for (Actor actor : List.of(Actor.DEPUTY_WITH, Actor.DEPUTY_WITHOUT, Actor.DEPUTY_EMPTY_GROUP,
                Actor.CROSS_DEPUTY, Actor.SUPPORTER_DEPUTY, Actor.USER_ROLES_ONLY_DEPUTY)) {
            MembershipTestHelper.insertUserRole(em, id(actor), "DEPUTY_ADMIN", teamId, null);
        }
        MembershipTestHelper.grantTeamDeputyPermission(em, id(Actor.DEPUTY_WITH), teamId, "MANAGE_SHIFTS");
        MembershipTestHelper.assignPermissionGroup(em, id(Actor.DEPUTY_EMPTY_GROUP), teamId, null, "DEPUTY_ADMIN");
        MembershipTestHelper.insertUserRole(em, id(Actor.USER_ROLES_ONLY_ADMIN), "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, id(Actor.OTHER_ADMIN), ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, id(Actor.OTHER_ADMIN), "ADMIN", otherTeamId, null);
        MembershipTestHelper.insertMembership(em, id(Actor.CROSS_DEPUTY), ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, id(Actor.CROSS_DEPUTY), "DEPUTY_ADMIN", otherTeamId, null);
        MembershipTestHelper.grantTeamDeputyPermission(em, id(Actor.CROSS_DEPUTY), otherTeamId, "MANAGE_SHIFTS");
        MembershipTestHelper.insertUserRole(em, id(Actor.SYSTEM_ADMIN), "SYSTEM_ADMIN", null, null);
        // 非公開チーム P: 部長・山田さん・食い違う人（memberships SUPPORTER＋user_roles DEPUTY_ADMIN）。
        MembershipTestHelper.insertMembership(em, id(Actor.ADMIN), ScopeType.TEAM, privateTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, id(Actor.ADMIN), "ADMIN", privateTeamId, null);
        MembershipTestHelper.insertMembership(em, id(Actor.OWNER), ScopeType.TEAM, privateTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, id(Actor.SUPPORTER_DEPUTY), ScopeType.TEAM, privateTeamId,
                RoleKind.SUPPORTER);
        MembershipTestHelper.insertUserRole(em, id(Actor.SUPPORTER_DEPUTY), "DEPUTY_ADMIN", privateTeamId, null);
        for (Fixture fixture : Fixture.values()) {
            schedules.put(fixture, saveSchedule(teamId, fixture, "希望の秘匿 " + fixture));
        }
        privateScheduleId = saveSchedule(privateTeamId, Fixture.COLLECTING, "非公開チームの希望");
        deletedParentScheduleId = saveSchedule(teamId, Fixture.COLLECTING, "削除済みの親");
        em.flush();
        em.clear();
        assertThat(requestRepository.findById(ABSENT_ID)).isEmpty();
    }

    @AfterTransaction
    void 機能フラグのキャッシュとチームをrollback後に戻す() {
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
        if (committedTeam != null) {
            committedTeam.rollbackAndDelete(fixtureTransactionManager, em);
        }
        if (committedPrivateTeam != null) {
            committedPrivateTeam.rollbackAndDelete(fixtureTransactionManager, em);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 期待表（確定仕様の区分 ①②）
    // ═════════════════════════════════════════════════════════════════════

    /** 在籍し、user_roles が DEPUTY_ADMIN で、このチームの MANAGE_SHIFTS が無い人（閲覧切替 ON で管理者の形の閲覧者になる）。 */
    private static boolean toggleViewer(Actor actor) {
        return actor == Actor.DEPUTY_WITHOUT || actor == Actor.DEPUTY_EMPTY_GROUP || actor == Actor.CROSS_DEPUTY
                || actor == Actor.SUPPORTER_DEPUTY;
    }

    /** 持ち主本人以外で管理操作のできない人の、他人の希望の更新・削除の期待（区分 ①・②）。 */
    static Expect expectedDenied(Actor actor, boolean toggle) {
        return toggleViewer(actor) && toggle ? Expect.FORBIDDEN : Expect.NOT_FOUND;
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1・2・4・11a: 閲覧切替 OFF の閲覧できない人
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"MEMBER", "MEMBER2", "DEPUTY_WITHOUT", "DEPUTY_EMPTY_GROUP", "CROSS_DEPUTY"})
    @DisplayName("AC-1: 閲覧切替 OFF で、一般メンバー・権限なし副部長（空の権限グループ・他チームでだけ権限あり）が山田さんの希望を PATCH・DELETE すると、親の状態 × 希望の形のすべてで不在と同一の 404 SHIFT_003、DB・監査・通知は不変")
    void 閲覧できない部員は不在と同一_切替OFF(Actor actor) throws Exception {
        assertDeniedMatrix(actor, false);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"SUPPORTER", "USER_ROLES_ONLY_ADMIN", "USER_ROLES_ONLY_DEPUTY"})
    @DisplayName("AC-2: サポーター（公開チーム）・元部長・元副部長が山田さんの希望を PATCH・DELETE すると、親の状態 × 希望の形のすべてで不在と同一の 404 SHIFT_003、DB・監査・通知は不変")
    void サポーターと元管理者は不在と同一(Actor actor) throws Exception {
        assertDeniedMatrix(actor, false);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"OTHER_ADMIN", "OUTSIDER", "SYSTEM_ADMIN"})
    @DisplayName("AC-4（固定）: 他チームの部長・部外者・チームロールの無い SYSTEM_ADMIN は、PATCH・DELETE とも親の状態 × 希望の形のすべてで不在と同一の 404、DB 不変")
    void 越境とシステム管理者は不在と同一(Actor actor) throws Exception {
        assertDeniedMatrix(actor, false);
    }

    @Test
    @DisplayName("AC-11a: 公開チームで、memberships SUPPORTER・user_roles DEPUTY_ADMIN・管理権限なしの人は、閲覧切替 OFF なら他人の希望の PATCH・DELETE が不在と同一の 404、DB 不変")
    void 食い違う人は切替OFFなら不在と同一_公開チーム() throws Exception {
        assertDeniedMatrix(Actor.SUPPORTER_DEPUTY, false);
    }

    @Test
    @DisplayName("AC-11a: 非公開チームでも、memberships SUPPORTER・user_roles DEPUTY_ADMIN の人は、閲覧切替 OFF なら他人の希望の PATCH・DELETE が不在と同一の 404、DB 不変")
    void 食い違う人は切替OFFなら不在と同一_非公開チーム() throws Exception {
        assertPrivateTeamDenied(false, Expect.NOT_FOUND);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-5・11b: 閲覧切替 ON
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"DEPUTY_WITHOUT", "DEPUTY_EMPTY_GROUP", "CROSS_DEPUTY", "SUPPORTER_DEPUTY",
            "MEMBER", "SUPPORTER", "USER_ROLES_ONLY_ADMIN", "USER_ROLES_ONLY_DEPUTY"})
    @DisplayName("AC-5・AC-11b（固定）／AC-1・2（red）: 閲覧切替 ON では、在籍する権限なし副部長（と食い違う人）は 403 COMMON_002・DB・監査・通知不変。一般メンバー・サポーター・元管理者は ON でも不在と同一の 404")
    void 切替ON(Actor actor) throws Exception {
        setDeputyViewToggle(teamSlug, true);
        assertDeniedMatrix(actor, true);
    }

    @Test
    @DisplayName("AC-11b（固定）: 非公開チームでも、memberships SUPPORTER・user_roles DEPUTY_ADMIN の人は、閲覧切替 ON なら他人の希望の PATCH・DELETE が 403 COMMON_002、DB 不変")
    void 食い違う人は切替ONなら403_非公開チーム() throws Exception {
        setDeputyViewToggle(privateTeamSlug, true);
        assertPrivateTeamDenied(true, Expect.FORBIDDEN);
    }

    @Test
    @DisplayName("AC-11（固定）: 食い違う人の本人の希望は、公開・非公開チームとも閲覧切替に依らず本人として PATCH 200・DELETE 204")
    void 食い違う人の本人の希望は本人として扱う() throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (boolean toggle : List.of(false, true)) {
            if (toggle) {
                setDeputyViewToggle(teamSlug, true);
                setDeputyViewToggle(privateTeamSlug, true);
            }
            for (Long scheduleId : List.of(schedules.get(Fixture.COLLECTING), privateScheduleId)) {
                String label = "食い違う人の本人 schedule=" + scheduleId + " toggle=" + toggle;
                Long patched = saveRequest(scheduleId, id(Actor.SUPPORTER_DEPUTY), Shape.SELF);
                MvcResult updated = perform(Actor.SUPPORTER_DEPUTY, update(patched, "AVAILABLE"));
                softly.assertThat(updated.getResponse().getStatus()).as(label + " PATCH: " + body(updated)).isEqualTo(200);
                Long deleted = saveRequest(scheduleId, id(Actor.SUPPORTER_DEPUTY), Shape.SELF);
                MvcResult removed = perform(Actor.SUPPORTER_DEPUTY, remove(deleted));
                softly.assertThat(removed.getResponse().getStatus()).as(label + " DELETE: " + body(removed)).isEqualTo(204);
            }
        }
        softly.assertAll();
    }

    private void assertDeniedMatrix(Actor actor, boolean toggle) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        Expect expect = expectedDenied(actor, toggle);
        for (Op op : Op.values()) {
            MvcResult absent = perform(actor, request(op, ABSENT_ID, "AVAILABLE"));
            for (Fixture fixture : Fixture.representatives()) {
                for (Shape shape : Shape.values()) {
                    Long requestId = saveRequest(schedules.get(fixture), id(Actor.OWNER), shape);
                    String label = op + " " + actor + " × " + fixture + " × " + shape + " (toggle=" + toggle + ")";
                    assertDenied(softly, actor, request(op, requestId, "AVAILABLE"), absent, expect, label);
                }
            }
        }
        softly.assertAll();
    }

    private void assertPrivateTeamDenied(boolean toggle, Expect expect) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Op op : Op.values()) {
            MvcResult absent = perform(Actor.SUPPORTER_DEPUTY, request(op, ABSENT_ID, "AVAILABLE"));
            for (Shape shape : Shape.values()) {
                Long requestId = saveRequest(privateScheduleId, id(Actor.OWNER), shape);
                String label = op + " 非公開チームの食い違う人 × " + shape + " (toggle=" + toggle + ")";
                assertDenied(softly, Actor.SUPPORTER_DEPUTY, request(op, requestId, "AVAILABLE"), absent, expect, label);
            }
        }
        softly.assertAll();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-3: 照会順序（状態の 409・期限の 409・preference の 400 まで届かない）
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"MEMBER", "DEPUTY_WITHOUT", "SUPPORTER", "SUPPORTER_DEPUTY",
            "USER_ROLES_ONLY_ADMIN", "USER_ROLES_ONLY_DEPUTY"})
    @DisplayName("AC-3: 閲覧できない人は、PUBLISHED・DRAFT・ARCHIVED（管理者なら 409 SHIFT_012）、期限切れの COLLECTING、preference の不正値（FOO・小文字）でも 409・400 にならず不在と同一の 404。DB・監査・通知は不変")
    void 照会順序_状態と期限とpreferenceに届かない(Actor actor) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Op op : Op.values()) {
            MvcResult absent = perform(actor, request(op, ABSENT_ID, "AVAILABLE"));
            for (Fixture fixture : List.of(Fixture.PUBLISHED, Fixture.DRAFT, Fixture.ARCHIVED_UNPUBLISHED,
                    Fixture.COLLECTING_PAST)) {
                Long requestId = saveRequest(schedules.get(fixture), id(Actor.OWNER), Shape.SELF);
                assertDenied(softly, actor, request(op, requestId, "AVAILABLE"), absent, Expect.NOT_FOUND,
                        op + " " + actor + " × " + fixture);
            }
        }
        for (String invalid : List.of("FOO", "preferred")) {
            MvcResult absent = perform(actor, update(ABSENT_ID, invalid));
            softly.assertThat(absent.getResponse().getStatus()).as("前提: 不在の ID は preference の検証より前に 404")
                    .isEqualTo(404);
            for (Fixture fixture : List.of(Fixture.COLLECTING, Fixture.ADJUSTING, Fixture.PUBLISHED)) {
                Long requestId = saveRequest(schedules.get(fixture), id(Actor.OWNER), Shape.SELF);
                assertDenied(softly, actor, update(requestId, invalid), absent, Expect.NOT_FOUND,
                        "preference=" + invalid + " " + actor + " × " + fixture);
            }
        }
        softly.assertAll();
    }

    @Test
    @DisplayName("AC-3 対照: 部長には状態違いで 409 SHIFT_012、不正な preference で 400 COMMON_001、山田さん本人には期限切れで 409 SHIFT_011 が届く（閲覧できない人の 404 との差は、正当な操作者にだけ届く業務上の応答）")
    void 照会順序の対照_正当な操作者には業務上の応答が届く() throws Exception {
        SoftAssertions softly = new SoftAssertions();
        Long published = saveRequest(schedules.get(Fixture.PUBLISHED), id(Actor.OWNER), Shape.SELF);
        assertStatusWithoutMutation(softly, Actor.ADMIN, update(published, "AVAILABLE"), new Expect(409, "SHIFT_012"),
                "部長 × PUBLISHED");
        Long collecting = saveRequest(schedules.get(Fixture.COLLECTING), id(Actor.OWNER), Shape.SELF);
        assertStatusWithoutMutation(softly, Actor.ADMIN, update(collecting, "FOO"), new Expect(400, "COMMON_001"),
                "部長 × preference=FOO");
        Long past = saveRequest(schedules.get(Fixture.COLLECTING_PAST), id(Actor.OWNER), Shape.SELF);
        assertStatusWithoutMutation(softly, Actor.OWNER, update(past, "AVAILABLE"), new Expect(409, "SHIFT_011"),
                "本人 × 期限切れ");
        softly.assertAll();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-6: 部長・権限あり副部長の正当な操作（管理者入力。変えない）
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"ADMIN", "DEPUTY_WITH"})
    @DisplayName("AC-6（固定）: 部長・権限あり副部長は COLLECTING（期限内・期限後）・ADJUSTING で、他人の希望を PATCH 200（印 ADMIN・監査 SHIFT_REQUEST_ADMIN_UPDATED・通知 UPDATED）、DELETE 204（ADMIN_DELETED・監査・通知 DELETED）")
    void 管理者の変更と削除(Actor admin) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Fixture fixture : List.of(Fixture.COLLECTING, Fixture.COLLECTING_PAST, Fixture.ADJUSTING)) {
            for (Shape shape : Shape.values()) {
                String label = admin + " × " + fixture + " × " + shape;
                Long patched = saveRequest(schedules.get(fixture), id(Actor.OWNER), shape);
                long auditBefore = auditCount("SHIFT_REQUEST_ADMIN_UPDATED");
                long eventsBefore = adminInputEvents(ShiftRequestAdminInputEvent.Action.UPDATED);
                MvcResult updated = perform(admin, update(patched, "STRONG_REST"));
                softly.assertThat(updated.getResponse().getStatus()).as(label + " PATCH: " + body(updated)).isEqualTo(200);
                Object[] row = requestRow(patched);
                softly.assertThat(row[0]).as(label + " preference").isEqualTo("STRONG_REST");
                softly.assertThat(row[1]).as(label + " input_source").isEqualTo("ADMIN");
                softly.assertThat(((Number) row[2]).longValue()).as(label + " admin_input_by").isEqualTo(id(admin));
                softly.assertThat(auditCount("SHIFT_REQUEST_ADMIN_UPDATED")).as(label + " 監査").isEqualTo(auditBefore + 1);
                softly.assertThat(adminInputEvents(ShiftRequestAdminInputEvent.Action.UPDATED)).as(label + " 通知")
                        .isEqualTo(eventsBefore + 1);

                Long deleted = saveRequest(schedules.get(fixture), id(Actor.OWNER), shape);
                auditBefore = auditCount("SHIFT_REQUEST_ADMIN_DELETED");
                eventsBefore = adminInputEvents(ShiftRequestAdminInputEvent.Action.DELETED);
                MvcResult removed = perform(admin, remove(deleted));
                softly.assertThat(removed.getResponse().getStatus()).as(label + " DELETE: " + body(removed)).isEqualTo(204);
                Object[] after = requestRow(deleted);
                softly.assertThat(after[3]).as(label + " delete_reason").isEqualTo("ADMIN_DELETED");
                softly.assertThat(after[4]).as(label + " deleted_at").isNotNull();
                softly.assertThat(auditCount("SHIFT_REQUEST_ADMIN_DELETED")).as(label + " 監査").isEqualTo(auditBefore + 1);
                softly.assertThat(adminInputEvents(ShiftRequestAdminInputEvent.Action.DELETED)).as(label + " 通知")
                        .isEqualTo(eventsBefore + 1);
            }
        }
        softly.assertAll();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"ADMIN", "DEPUTY_WITH"})
    @DisplayName("AC-6（固定）: 部長・権限あり副部長は DRAFT・PUBLISHED・ARCHIVED で PATCH・DELETE とも 409 SHIFT_012、COLLECTING の不正な preference は 400 COMMON_001。いずれも DB・監査・通知は不変")
    void 管理者の状態違いと不正値(Actor admin) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Fixture fixture : List.of(Fixture.DRAFT, Fixture.PUBLISHED, Fixture.ARCHIVED_UNPUBLISHED)) {
            for (Op op : Op.values()) {
                Long requestId = saveRequest(schedules.get(fixture), id(Actor.OWNER), Shape.SELF);
                assertStatusWithoutMutation(softly, admin, request(op, requestId, "AVAILABLE"),
                        new Expect(409, "SHIFT_012"), admin + " " + op + " × " + fixture);
            }
            Long invalid = saveRequest(schedules.get(fixture), id(Actor.OWNER), Shape.SELF);
            assertStatusWithoutMutation(softly, admin, update(invalid, "FOO"), new Expect(409, "SHIFT_012"),
                    admin + " preference=FOO × " + fixture + "（状態の確認が先）");
        }
        for (String invalid : List.of("FOO", "preferred")) {
            Long requestId = saveRequest(schedules.get(Fixture.COLLECTING), id(Actor.OWNER), Shape.SELF);
            assertStatusWithoutMutation(softly, admin, update(requestId, invalid), new Expect(400, "COMMON_001"),
                    admin + " preference=" + invalid);
        }
        softly.assertAll();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-7: 持ち主本人（変えない。本人の DELETE が状態を見ないのは Q1 で別 CMP）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-7（固定）: 山田さん本人の PATCH は COLLECTING 期限内で 200（管理者入力の印を外す）、ADJUSTING・PUBLISHED・DRAFT・ARCHIVED は 409 SHIFT_012、期限後は 409 SHIFT_011、不正な preference は状態・期限の確認の後に 400。いずれも監査・通知なし")
    void 本人の更新() throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Shape shape : Shape.values()) {
            Long requestId = saveRequest(schedules.get(Fixture.COLLECTING), id(Actor.OWNER), shape);
            Map<String, String> before = snapshot();
            MvcResult updated = perform(Actor.OWNER, update(requestId, "WEAK_REST"));
            softly.assertThat(updated.getResponse().getStatus()).as("本人 × " + shape + ": " + body(updated)).isEqualTo(200);
            Object[] row = requestRow(requestId);
            softly.assertThat(row[0]).as("本人 × " + shape + " preference").isEqualTo("WEAK_REST");
            softly.assertThat(row[1]).as("本人 × " + shape + " 印を外す").isEqualTo("SELF");
            softly.assertThat(row[2]).as("本人 × " + shape + " admin_input_by").isNull();
            Map<String, String> after = snapshot();
            softly.assertThat(after.get("audit_logs_total")).as("本人の更新は監査ログを書かない")
                    .isEqualTo(before.get("audit_logs_total"));
            softly.assertThat(after.get("admin_input_events")).as("本人の更新は通知しない")
                    .isEqualTo(before.get("admin_input_events"));
        }
        for (Fixture fixture : List.of(Fixture.ADJUSTING, Fixture.PUBLISHED, Fixture.DRAFT, Fixture.ARCHIVED_UNPUBLISHED)) {
            Long requestId = saveRequest(schedules.get(fixture), id(Actor.OWNER), Shape.SELF);
            assertStatusWithoutMutation(softly, Actor.OWNER, update(requestId, "AVAILABLE"), new Expect(409, "SHIFT_012"),
                    "本人 × " + fixture);
            Long invalid = saveRequest(schedules.get(fixture), id(Actor.OWNER), Shape.SELF);
            assertStatusWithoutMutation(softly, Actor.OWNER, update(invalid, "FOO"), new Expect(409, "SHIFT_012"),
                    "本人 preference=FOO × " + fixture + "（状態の確認が先）");
        }
        Long past = saveRequest(schedules.get(Fixture.COLLECTING_PAST), id(Actor.OWNER), Shape.SELF);
        assertStatusWithoutMutation(softly, Actor.OWNER, update(past, "FOO"), new Expect(409, "SHIFT_011"),
                "本人 preference=FOO × 期限後（期限の確認が先）");
        Long invalid = saveRequest(schedules.get(Fixture.COLLECTING), id(Actor.OWNER), Shape.SELF);
        assertStatusWithoutMutation(softly, Actor.OWNER, update(invalid, "FOO"), new Expect(400, "COMMON_001"),
                "本人 preference=FOO × COLLECTING");
        softly.assertAll();
    }

    @Test
    @DisplayName("AC-7（固定）: 山田さん本人の DELETE は、親の状態（期限後を含む）・希望の形に依らず 204 で WITHDRAWN（現状どおり。Q1 は別 CMP）。監査・通知なし")
    void 本人の取り下げ() throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Fixture fixture : Fixture.values()) {
            for (Shape shape : Shape.values()) {
                String label = "本人の取り下げ × " + fixture + " × " + shape;
                Long requestId = saveRequest(schedules.get(fixture), id(Actor.OWNER), shape);
                Map<String, String> before = snapshot();
                MvcResult removed = perform(Actor.OWNER, remove(requestId));
                softly.assertThat(removed.getResponse().getStatus()).as(label + ": " + body(removed)).isEqualTo(204);
                softly.assertThat(requestRow(requestId)[3]).as(label + " delete_reason").isEqualTo("WITHDRAWN");
                Map<String, String> after = snapshot();
                softly.assertThat(after.get("audit_logs_total")).as(label + " 監査").isEqualTo(before.get("audit_logs_total"));
                softly.assertThat(after.get("admin_input_events")).as(label + " 通知")
                        .isEqualTo(before.get("admin_input_events"));
            }
        }
        softly.assertAll();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-8: 論理削除済みの希望・削除済みの親
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"OWNER", "ADMIN", "DEPUTY_WITH", "MEMBER", "SUPPORTER",
            "USER_ROLES_ONLY_ADMIN", "DEPUTY_WITHOUT"})
    @DisplayName("AC-8（固定）: 取り下げ（WITHDRAWN）・管理者削除（ADMIN_DELETED）・親の削除（PARENT_DELETED）・枠の削除（SLOT_DELETED）で論理削除済みの希望と、親が論理削除済みの希望は、誰が叩いても不在と同一の 404 SHIFT_003（切替 ON の副部長を含む）、DB 不変")
    void 論理削除済みは全主体で不在と同一(Actor actor) throws Exception {
        if (actor == Actor.DEPUTY_WITHOUT) {
            setDeputyViewToggle(teamSlug, true);
        }
        SoftAssertions softly = new SoftAssertions();
        for (Op op : Op.values()) {
            MvcResult absent = perform(actor, request(op, ABSENT_ID, "AVAILABLE"));
            for (ShiftRequestDeleteReason reason : ShiftRequestDeleteReason.values()) {
                Long requestId = saveRequest(schedules.get(Fixture.COLLECTING), id(Actor.OWNER), Shape.SELF);
                softDeleteRequest(requestId, reason);
                assertDenied(softly, actor, request(op, requestId, "AVAILABLE"), absent, Expect.NOT_FOUND,
                        op + " " + actor + " × 論理削除 " + reason);
            }
            Long orphan = saveRequest(deletedParentScheduleId, id(Actor.OWNER), Shape.SELF);
            softDeleteSchedule(deletedParentScheduleId);
            assertDenied(softly, actor, request(op, orphan, "AVAILABLE"), absent, Expect.NOT_FOUND,
                    op + " " + actor + " × 親が論理削除済み");
            restoreSchedule(deletedParentScheduleId);
        }
        softly.assertAll();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-9: 認可より前に決まる応答
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-9（固定）: 未認証は PATCH・DELETE とも、実在 ID と不在 ID で同じ 401（本文・Content-Type も同一）、DB 不変")
    void 未認証は実在と不在で同じ401() throws Exception {
        Long requestId = saveRequest(schedules.get(Fixture.COLLECTING), id(Actor.OWNER), Shape.SELF);
        SoftAssertions softly = new SoftAssertions();
        Map<String, String> before = snapshot();
        for (Op op : Op.values()) {
            MvcResult actual = mockMvc.perform(request(op, requestId, "AVAILABLE").header("Accept-Language", "ja"))
                    .andReturn();
            MvcResult absent = mockMvc.perform(request(op, ABSENT_ID, "AVAILABLE").header("Accept-Language", "ja"))
                    .andReturn();
            softly.assertThat(actual.getResponse().getStatus()).as("未認証 " + op).isEqualTo(401);
            assertSameAsAbsent(softly, actual, absent, "未認証 " + op);
        }
        softly.assertThat(snapshot()).isEqualTo(before);
        softly.assertAll();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"MEMBER", "SUPPORTER", "USER_ROLES_ONLY_ADMIN", "OUTSIDER", "ADMIN", "OWNER"})
    @DisplayName("AC-9（固定）: PATCH の本文の検証違反（未知の項目・preference 欠落・note 201 字）は、主体に依らず実在・不在とも同じ 400 COMMON_001（Facade より前）、DB 不変")
    void 本文の検証違反は実在と不在で同じ400(Actor actor) throws Exception {
        Long requestId = saveRequest(schedules.get(Fixture.COLLECTING), id(Actor.OWNER), Shape.SELF);
        SoftAssertions softly = new SoftAssertions();
        Map<String, String> before = snapshot();
        for (String json : List.of("{\"preference\":\"AVAILABLE\",\"unknownField\":1}", "{\"note\":\"x\"}",
                "{\"preference\":\"AVAILABLE\",\"note\":\"" + "あ".repeat(201) + "\"}")) {
            MvcResult actual = perform(actor, rawUpdate(requestId, json));
            MvcResult absent = perform(actor, rawUpdate(ABSENT_ID, json));
            String label = actor + " " + (json.length() > 60 ? json.substring(0, 60) + "…" : json);
            softly.assertThat(actual.getResponse().getStatus()).as(label + ": " + body(actual)).isEqualTo(400);
            softly.assertThat(code(actual)).as(label).isEqualTo("COMMON_001");
            assertSameAsAbsent(softly, actual, absent, label);
        }
        softly.assertThat(snapshot()).isEqualTo(before);
        softly.assertAll();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"MEMBER", "SUPPORTER", "USER_ROLES_ONLY_ADMIN"})
    @DisplayName("AC-9（固定）: ID が 0・-1・Long.MAX_VALUE の PATCH・DELETE は、一般メンバー・サポーター・元部長でも不在と同じ 404。数値でない ID は 400")
    void 境界のIDは不在と同じ(Actor actor) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Op op : Op.values()) {
            MvcResult absent = perform(actor, request(op, 999_999_999L, "AVAILABLE"));
            softly.assertThat(absent.getResponse().getStatus()).as(op + " 不在").isEqualTo(404);
            for (Long boundary : List.of(0L, -1L, Long.MAX_VALUE)) {
                assertSameAsAbsent(softly, perform(actor, request(op, boundary, "AVAILABLE")), absent, op + " " + boundary);
            }
        }
        softly.assertThat(perform(actor, rawUpdate("abc", "{\"preference\":\"AVAILABLE\"}")).getResponse().getStatus())
                .as("数値でない ID の PATCH").isEqualTo(400);
        softly.assertThat(perform(actor, delete(REQUESTS + "/{id}", "abc")).getResponse().getStatus())
                .as("数値でない ID の DELETE").isEqualTo(400);
        softly.assertAll();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-10: 閲覧は変えない
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-10（固定）: 希望一覧・サマリーは、部長・権限あり副部長・切替 ON の権限なし副部長（と食い違う人）だけ 200。一般メンバーと切替 OFF の副部長は公開側（COLLECTING）403・未公開（DRAFT）404、サポーター・食い違う人（OFF）・元管理者は 403、越境・SYSTEM_ADMIN は 404。自分の一覧には他人の希望が出ない")
    void 閲覧は不変() throws Exception {
        Long othersCollecting = saveRequest(schedules.get(Fixture.COLLECTING), id(Actor.OWNER), Shape.SELF);
        saveRequest(schedules.get(Fixture.DRAFT), id(Actor.OWNER), Shape.SELF);
        SoftAssertions softly = new SoftAssertions();
        for (boolean toggle : List.of(false, true)) {
            if (toggle) {
                setDeputyViewToggle(teamSlug, true);
            }
            for (Actor actor : Actor.values()) {
                for (Fixture fixture : List.of(Fixture.COLLECTING, Fixture.DRAFT)) {
                    int expected = expectedListStatus(actor, fixture, toggle);
                    Long scheduleId = schedules.get(fixture);
                    String label = actor + " × " + fixture + " (toggle=" + toggle + ")";
                    MvcResult list = perform(actor, get(REQUESTS).param("scheduleId", scheduleId.toString()));
                    softly.assertThat(list.getResponse().getStatus()).as("一覧 " + label + ": " + body(list))
                            .isEqualTo(expected);
                    MvcResult summary = perform(actor, get(REQUESTS + "/summary").param("scheduleId", scheduleId.toString()));
                    softly.assertThat(summary.getResponse().getStatus()).as("サマリー " + label + ": " + body(summary))
                            .isEqualTo(expected);
                    if (expected == 200) {
                        softly.assertThat(body(list)).as("一覧の中身 " + label).contains("\"id\":"
                                + (fixture == Fixture.COLLECTING ? othersCollecting : ""));
                    }
                }
            }
        }
        for (Actor actor : List.of(Actor.MEMBER, Actor.DEPUTY_WITHOUT, Actor.ADMIN)) {
            MvcResult mine = perform(actor, get("/api/v1/shifts/my/requests"));
            softly.assertThat(mine.getResponse().getStatus()).as("自分の一覧 " + actor).isEqualTo(200);
            softly.assertThat(body(mine)).as("自分の一覧に他人の希望が出ない " + actor)
                    .doesNotContain("\"id\":" + othersCollecting + ",");
        }
        MvcResult own = perform(Actor.OWNER, get("/api/v1/shifts/my/requests"));
        softly.assertThat(body(own)).as("山田さんの一覧には自分の希望が出る").contains("\"id\":" + othersCollecting + ",");
        softly.assertAll();
    }

    /** 陣立て書 §1.3 の閲覧表（是正の前後で同じ）。 */
    private static int expectedListStatus(Actor actor, Fixture fixture, boolean toggle) {
        return switch (actor) {
            case ADMIN, DEPUTY_WITH -> 200;
            case DEPUTY_WITHOUT, DEPUTY_EMPTY_GROUP, CROSS_DEPUTY -> toggle ? 200 : fixture == Fixture.DRAFT ? 404 : 403;
            case SUPPORTER_DEPUTY -> toggle ? 200 : 403;
            case MEMBER, MEMBER2, OWNER -> fixture == Fixture.DRAFT ? 404 : 403;
            case SUPPORTER, USER_ROLES_ONLY_ADMIN, USER_ROLES_ONLY_DEPUTY -> 403;
            case OTHER_ADMIN, OUTSIDER, SYSTEM_ADMIN -> 404;
        };
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-13【実測】: 照会本数と scope 解決の回数（是正前の main で基準値を取る）
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 是正前の main（{@code 35b894082e}）で、この fixture・この測り方（{@link SqlIntentCounter#captureCurrentThread}、
     * 暖機 1 回のあと、成功する操作は暖機用と測定用の希望を分ける）で実測した Facade 全体の SQL 本数の基準値。
     * キーは「EP 主体 親 切替」、行末の注記は是正前の応答（OK＝成功、他はエラーコード）。是正後も同じ条件で測り、全主体で基準値以下で
     * あることを確かめる（陣立て書 AC-13・マスター裁定「増やさない」。基準値は上げない）。
     */
    static final Map<String, Long> SQL_BASELINE = Map.ofEntries(
            Map.entry("DELETE ADMIN COLLECTING OFF", 12L), // OK
            Map.entry("DELETE ADMIN DRAFT OFF", 10L), // SHIFT_012
            Map.entry("DELETE DEPUTY_WITH COLLECTING OFF", 13L), // OK
            Map.entry("DELETE DEPUTY_WITH DRAFT OFF", 11L), // SHIFT_012
            Map.entry("DELETE DEPUTY_WITHOUT COLLECTING OFF", 8L), // COMMON_002
            Map.entry("DELETE DEPUTY_WITHOUT COLLECTING ON", 8L), // COMMON_002
            Map.entry("DELETE DEPUTY_WITHOUT DRAFT OFF", 8L), // COMMON_002
            Map.entry("DELETE DEPUTY_WITHOUT DRAFT ON", 8L), // COMMON_002
            Map.entry("DELETE MEMBER COLLECTING OFF", 7L), // COMMON_002
            Map.entry("DELETE MEMBER DRAFT OFF", 7L), // COMMON_002
            Map.entry("DELETE OTHER_ADMIN COLLECTING OFF", 8L), // SHIFT_003
            Map.entry("DELETE OTHER_ADMIN DRAFT OFF", 8L), // SHIFT_003
            Map.entry("DELETE OWNER COLLECTING OFF", 5L), // OK
            Map.entry("DELETE OWNER DRAFT OFF", 5L), // OK
            Map.entry("DELETE SUPPORTER COLLECTING OFF", 7L), // COMMON_002
            Map.entry("DELETE SUPPORTER DRAFT OFF", 7L), // COMMON_002
            Map.entry("DELETE SYSTEM_ADMIN COLLECTING OFF", 8L), // SHIFT_003
            Map.entry("DELETE SYSTEM_ADMIN DRAFT OFF", 8L), // SHIFT_003
            Map.entry("DELETE USER_ROLES_ONLY_ADMIN COLLECTING OFF", 9L), // COMMON_002
            Map.entry("DELETE USER_ROLES_ONLY_ADMIN DRAFT OFF", 9L), // COMMON_002
            Map.entry("DELETE USER_ROLES_ONLY_DEPUTY COLLECTING OFF", 9L), // COMMON_002
            Map.entry("DELETE USER_ROLES_ONLY_DEPUTY DRAFT OFF", 9L), // COMMON_002
            Map.entry("PATCH ADMIN COLLECTING OFF", 11L), // OK
            Map.entry("PATCH ADMIN DRAFT OFF", 10L), // SHIFT_012
            Map.entry("PATCH DEPUTY_WITH COLLECTING OFF", 12L), // OK
            Map.entry("PATCH DEPUTY_WITH DRAFT OFF", 11L), // SHIFT_012
            Map.entry("PATCH DEPUTY_WITHOUT COLLECTING OFF", 8L), // COMMON_002
            Map.entry("PATCH DEPUTY_WITHOUT COLLECTING ON", 8L), // COMMON_002
            Map.entry("PATCH DEPUTY_WITHOUT DRAFT OFF", 8L), // COMMON_002
            Map.entry("PATCH DEPUTY_WITHOUT DRAFT ON", 8L), // COMMON_002
            Map.entry("PATCH MEMBER COLLECTING OFF", 7L), // COMMON_002
            Map.entry("PATCH MEMBER DRAFT OFF", 7L), // COMMON_002
            Map.entry("PATCH OTHER_ADMIN COLLECTING OFF", 8L), // SHIFT_003
            Map.entry("PATCH OTHER_ADMIN DRAFT OFF", 8L), // SHIFT_003
            Map.entry("PATCH OWNER COLLECTING OFF", 6L), // OK
            Map.entry("PATCH OWNER DRAFT OFF", 6L), // SHIFT_012
            Map.entry("PATCH SUPPORTER COLLECTING OFF", 7L), // COMMON_002
            Map.entry("PATCH SUPPORTER DRAFT OFF", 7L), // COMMON_002
            Map.entry("PATCH SYSTEM_ADMIN COLLECTING OFF", 8L), // SHIFT_003
            Map.entry("PATCH SYSTEM_ADMIN DRAFT OFF", 8L), // SHIFT_003
            Map.entry("PATCH USER_ROLES_ONLY_ADMIN COLLECTING OFF", 9L), // COMMON_002
            Map.entry("PATCH USER_ROLES_ONLY_ADMIN DRAFT OFF", 9L), // COMMON_002
            Map.entry("PATCH USER_ROLES_ONLY_DEPUTY COLLECTING OFF", 9L), // COMMON_002
            Map.entry("PATCH USER_ROLES_ONLY_DEPUTY DRAFT OFF", 9L) // COMMON_002
    );

    @Test
    @DisplayName("AC-13（実測）: 他人の希望の更新・削除の Facade の SQL 本数（暖機 1 回のあと）と scope 解決の回数を、COLLECTING・DRAFT × 主体ごとに測る。scope 解決は 1 回、SQL 本数は是正前の基準値以下")
    void 照会本数とscope解決の回数() throws Exception {
        Map<String, String> measured = new TreeMap<>();
        SoftAssertions softly = new SoftAssertions();
        for (boolean toggle : List.of(false, true)) {
            if (toggle) {
                setDeputyViewToggle(teamSlug, true);
            }
            List<Actor> subjects = toggle ? List.of(Actor.DEPUTY_WITHOUT)
                    : List.of(Actor.ADMIN, Actor.DEPUTY_WITH, Actor.DEPUTY_WITHOUT, Actor.MEMBER, Actor.SUPPORTER,
                    Actor.USER_ROLES_ONLY_ADMIN, Actor.USER_ROLES_ONLY_DEPUTY, Actor.OTHER_ADMIN, Actor.SYSTEM_ADMIN,
                    Actor.OWNER);
            for (Actor actor : subjects) {
                for (Fixture fixture : List.of(Fixture.COLLECTING, Fixture.DRAFT)) {
                    for (Op op : Op.values()) {
                        String key = op + " " + actor + " " + fixture + " " + (toggle ? "ON" : "OFF");
                        Measurement m = measure(op, actor, fixture);
                        measured.put(key, "sql=" + m.sql() + " scope=" + m.scopeCalls() + " outcome=" + m.outcome());
                        softly.assertThat(m.scopeCalls()).as(key + " scope 解決は 1 回").isEqualTo(1);
                        Long baseline = SQL_BASELINE.get(key);
                        softly.assertThat(baseline).as(key + " の基準値がある").isNotNull();
                        if (baseline != null) {
                            softly.assertThat(m.sql()).as(key + " SQL 本数は是正前の基準値以下").isLessThanOrEqualTo(baseline);
                        }
                    }
                }
            }
        }
        measured.forEach((key, value) -> System.out.println("[AC-13] " + key + " " + value));
        softly.assertAll();
    }

    record Measurement(long sql, int scopeCalls, String outcome) {
    }

    /** 1 回暖機してから、同じ形の別の希望で Facade を 1 回呼んで測る（例外は応答として記録する）。 */
    private Measurement measure(Op op, Actor actor, Fixture fixture) {
        ShiftRequestService target = AopTestUtils.getUltimateTargetObject(requestService);
        ShiftRequestService spied = Mockito.mock(ShiftRequestService.class,
                Mockito.withSettings().spiedInstance(target).defaultAnswer(Mockito.CALLS_REAL_METHODS));
        ShiftRequestFacade facade = new ShiftRequestFacade(spied, adminInputService, manageGate, roleService,
                accessControlService, userStatusLookupService, auditLogService);
        invoke(facade, op, actor, saveRequest(schedules.get(fixture), id(Actor.OWNER), Shape.SELF));
        Long requestId = saveRequest(schedules.get(fixture), id(Actor.OWNER), Shape.SELF);
        em.flush();
        em.clear();
        Mockito.clearInvocations(spied);
        String outcome;
        long sql;
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            outcome = invoke(facade, op, actor, requestId);
            sql = capture.totalCount();
        }
        int scopeCalls = (int) Mockito.mockingDetails(spied).getInvocations().stream()
                .filter(invocation -> "resolveRequestScope".equals(invocation.getMethod().getName()))
                .count();
        return new Measurement(sql, scopeCalls, outcome);
    }

    private String invoke(ShiftRequestFacade facade, Op op, Actor actor, Long requestId) {
        try {
            switch (op) {
                case PATCH -> facade.updateRequest(requestId, new UpdateShiftRequestRequest("AVAILABLE", "測定"), id(actor));
                case DELETE -> facade.deleteRequest(requestId, id(actor));
                default -> throw new IllegalStateException(op.name());
            }
            return "OK";
        } catch (BusinessException e) {
            return e.getErrorCode().getCode();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /** 拒否の確認: status・code、DB（希望の全列と件数・監査件数・通知イベント）不変、404 なら不在と status・本文・Content-Type が一致。 */
    private void assertDenied(SoftAssertions softly, Actor actor, MockHttpServletRequestBuilder request, MvcResult absent,
                              Expect expect, String label) throws Exception {
        Map<String, String> before = snapshot();
        MvcResult actual = perform(actor, request);
        softly.assertThat(actual.getResponse().getStatus()).as(label + " status: " + body(actual))
                .isEqualTo(expect.status());
        softly.assertThat(code(actual)).as(label + " code").isEqualTo(expect.code());
        softly.assertThat(snapshot()).as(label + " 拒否は DB・監査・通知を変えない").isEqualTo(before);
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
        softly.assertThat(snapshot()).as(label + " DB・監査・通知不変").isEqualTo(before);
    }

    private static void assertSameAsAbsent(SoftAssertions softly, MvcResult actual, MvcResult absent, String label)
            throws Exception {
        softly.assertThat(actual.getResponse().getStatus()).as(label + " status = 不在").isEqualTo(
                absent.getResponse().getStatus());
        softly.assertThat(body(actual)).as(label + " 本文 = 不在").isEqualTo(body(absent));
        softly.assertThat(actual.getResponse().getContentType()).as(label + " Content-Type = 不在")
                .isEqualTo(absent.getResponse().getContentType());
    }

    private MockHttpServletRequestBuilder request(Op op, Long requestId, String preference) throws Exception {
        return op == Op.PATCH ? update(requestId, preference) : remove(requestId);
    }

    private MockHttpServletRequestBuilder update(Long requestId, String preference) throws Exception {
        return rawUpdate(requestId, objectMapper.writeValueAsString(Map.of("preference", preference, "note", "試練")));
    }

    private static MockHttpServletRequestBuilder rawUpdate(Object requestId, String json) {
        return patch(REQUESTS + "/{id}", requestId).contentType(MediaType.APPLICATION_JSON).content(json);
    }

    private static MockHttpServletRequestBuilder remove(Long requestId) {
        return delete(REQUESTS + "/{id}", requestId);
    }

    /** 希望を作る（日付は希望ごとに変え、一意制約に当てない）。ADMIN_MARKED は部長の管理者入力の印つき。 */
    private Long saveRequest(Long scheduleId, Long ownerId, Shape shape) {
        dateSeq++;
        ShiftRequestEntity entity = ShiftRequestEntity.builder()
                .scheduleId(scheduleId).userId(ownerId)
                .slotDate(LocalDate.of(2030, 1, 1).plusDays(dateSeq))
                .preference(ShiftPreference.PREFERRED).note("希望の秘匿の試練 " + shape).build();
        if (shape == Shape.ADMIN_MARKED) {
            entity.markAdminInput(id(Actor.ADMIN), Instant.parse("2029-12-20T00:00:00Z"));
        }
        Long requestId = requestRepository.save(entity).getId();
        em.flush();
        return requestId;
    }

    private Long saveSchedule(Long team, Fixture fixture, String title) {
        return scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(team).title(title)
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(LocalDate.of(2030, 1, 1)).endDate(LocalDate.of(2030, 12, 31))
                .status(fixture.status)
                .publishedAt(fixture.published ? LocalDateTime.of(2029, 12, 1, 9, 0) : null)
                .requestDeadline(fixture.beforeDeadline ? LocalDateTime.now().plusDays(30) : LocalDateTime.now().minusHours(1))
                .createdBy(id(Actor.ADMIN)).build()).getId();
    }

    private void softDeleteRequest(Long requestId, ShiftRequestDeleteReason reason) {
        em.flush();
        em.createNativeQuery("UPDATE shift_requests SET deleted_at = UTC_TIMESTAMP(), delete_reason = :reason "
                        + "WHERE id = :id")
                .setParameter("reason", reason.name()).setParameter("id", requestId).executeUpdate();
        em.clear();
    }

    private void softDeleteSchedule(Long scheduleId) {
        em.flush();
        em.createNativeQuery("UPDATE shift_schedules SET deleted_at = NOW() WHERE id = :id")
                .setParameter("id", scheduleId).executeUpdate();
        em.clear();
    }

    private void restoreSchedule(Long scheduleId) {
        em.flush();
        em.createNativeQuery("UPDATE shift_schedules SET deleted_at = NULL WHERE id = :id")
                .setParameter("id", scheduleId).executeUpdate();
        em.clear();
    }

    private Object[] requestRow(Long requestId) {
        em.flush();
        em.clear();
        return (Object[]) em.createNativeQuery("SELECT preference, input_source, admin_input_by, delete_reason, deleted_at "
                        + "FROM shift_requests WHERE id = :id")
                .setParameter("id", requestId).getSingleResult();
    }

    private long auditCount(String eventType) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM audit_logs WHERE event_type = :t")
                .setParameter("t", eventType).getSingleResult()).longValue();
    }

    private long adminInputEvents(ShiftRequestAdminInputEvent.Action action) {
        return applicationEvents.stream(ShiftRequestAdminInputEvent.class).filter(e -> e.action() == action).count();
    }

    /** 本 IT のチームのシフト表配下の希望を全列そのまま、希望の総数、監査ログの総数、管理者入力の通知イベント数を文字列にする。 */
    private Map<String, String> snapshot() {
        em.flush();
        em.clear();
        Map<String, String> result = new LinkedHashMap<>();
        result.put("shift_requests", rows("SELECT * FROM shift_requests WHERE schedule_id IN "
                + "(SELECT id FROM shift_schedules WHERE team_id IN (:tid, :pid)) ORDER BY id"));
        result.put("shift_requests_total", String.valueOf(scalar("SELECT COUNT(*) FROM shift_requests")));
        result.put("audit_logs_total", String.valueOf(scalar("SELECT COUNT(*) FROM audit_logs")));
        result.put("admin_input_notifications", String.valueOf(scalar(
                "SELECT COUNT(*) FROM notifications WHERE notification_type = 'SHIFT_REQUEST_ADMIN_INPUT'")));
        result.put("admin_input_events", String.valueOf(applicationEvents.stream(ShiftRequestAdminInputEvent.class).count()));
        return result;
    }

    private String rows(String sql) {
        @SuppressWarnings("unchecked")
        List<Object> rows = em.createNativeQuery(sql).setParameter("tid", teamId).setParameter("pid", privateTeamId)
                .getResultList();
        return rows.stream().map(r -> r instanceof Object[] cols ? Arrays.deepToString(cols) : String.valueOf(r))
                .toList().toString();
    }

    private long scalar(String sql) {
        return ((Number) em.createNativeQuery(sql).getSingleResult()).longValue();
    }

    private void setDeputyViewToggle(String slug, boolean enabled) throws Exception {
        MvcResult result = perform(Actor.ADMIN, patch("/api/v1/teams/{slug}/shift-settings", slug)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("deputyShiftViewEnabled", enabled))));
        assertThat(result.getResponse().getStatus()).as("閲覧切替の設定（前提）: " + body(result)).isEqualTo(200);
    }

    /** 非公開（MEMBERS_AND_ABOVE）のチームを先に commit する（{@link TeamOrgFixtureHelper#commitTeam} の非公開版）。 */
    private TeamOrgFixtureHelper.CommittedTeam commitMembersOnlyTeam(String name) {
        String slug = "fixture-" + UUID.randomUUID().toString().substring(0, 18);
        TransactionTemplate tx = new TransactionTemplate(fixtureTransactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        Long id = tx.execute(status -> {
            em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                            + "created_at, updated_at) VALUES (:name, 'MEMBERS_AND_ABOVE', 1, 0, 0, :slug, NOW(), NOW())")
                    .setParameter("name", name).setParameter("slug", slug).executeUpdate();
            return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                    .setParameter("slug", slug).getSingleResult()).longValue();
        });
        return new TeamOrgFixtureHelper.CommittedTeam(id, slug);
    }

    private Long newUser() {
        long id = UUID.randomUUID().getMostSignificantBits() & Long.MAX_VALUE;
        MembershipTestHelper.insertActiveUser(em, id);
        return id;
    }

    private Long saveTeam() {
        return teamRepository.saveAndFlush(TeamEntity.builder()
                .name("希望秘匿の他チーム").slug("rqcon-" + UUID.randomUUID().toString().substring(0, 20))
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
