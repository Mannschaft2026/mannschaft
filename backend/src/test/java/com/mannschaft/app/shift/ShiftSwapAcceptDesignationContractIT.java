package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.RoleClaimResolver;
import com.mannschaft.app.auth.service.StatusClaimResolver;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.entity.ShiftSwapRequestEntity;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.repository.ShiftSwapRequestRepository;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.test.context.transaction.AfterTransaction;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261223-1753（試練）: 相手を指名した交代依頼（SPECIFIC）は、指名された人しか承諾できない。
 *
 * <p>是正前は {@code acceptSwapRequest} が「PENDING であること」と「申請者本人でないこと」しか見ず、指名されていない
 * 同チームの一般メンバー・管理者でも 200 ACCEPTED にできた（設計 01:214,226 / 03:255 / 03:1019 は指名相手以外を拒否）。</p>
 *
 * <p>本 IT が固定する受け入れ条件（陣立て書の AC 表と改訂。P=非 HIDDEN〔FULL=PUBLISHED・公開済み ARCHIVED と
 * MASKED=COLLECTING・ADJUSTING〕、H=HIDDEN〔DRAFT・未公開 ARCHIVED〕）:</p>
 * <ul>
 *   <li>承諾できる人 = 在籍・非 SUPPORTER・申請者以外で、OPEN_CALL（{@code isOpenCall=true} の旧行を含む）または
 *       SPECIFIC かつ {@code targetUserIds} に自分を含む。宛先が null・空・壊れた値の SPECIFIC は誰も承諾できない。</li>
 *   <li>承諾できない人のうち、閲覧できる人（{@code canView}: ADMIN・MANAGE_SHIFTS 付き DEPUTY・閲覧切替 ON の権限なし DEPUTY）は
 *       403 {@code COMMON_002}、閲覧できない人は不在の swapId と status・本文・Content-Type まで同一の 404 {@code SHIFT_005}。</li>
 *   <li>SUPPORTER・user_roles のみの ADMIN は指名の有無に依らず承諾できず、依頼を閲覧できないので不在の swapId と同一の
 *       404 {@code SHIFT_005}（CMP-261224-1608 Q3 で 403 から改訂。承諾の成功条件は変えない）。越境・部外者・SYSTEM_ADMIN は
 *       404、申請者本人は 400 {@code SHIFT_016}（従来どおり）。拒否はすべて DB 不変。</li>
 *   <li>指名外の人が ACCEPTED/APPROVED/REJECTED/CANCELLED を叩いても 409 にならず 404（閲覧できる人は 403）。
 *       指名された人・OPEN_CALL は従来どおり 409 {@code SHIFT_013}。</li>
 *   <li>承認時にも指名を確かめる（マスター裁可 2026-12-23）: SPECIFIC で受諾者が宛先に含まれない ACCEPTED は APPROVE を
 *       403 {@code COMMON_002} で拒否し、依頼・枠の担当・割当履歴はすべて不変。REJECT はできる。</li>
 *   <li>一般メンバーの一覧の PENDING（申請者本人の依頼を除く）＝ 承諾が 200 になる依頼の集合。</li>
 * </ul>
 *
 * <p>同時承諾（S2 の 2 人）は commit が要るので {@code ShiftSwapAcceptDesignationConcurrencyIT} に置く。
 * 実 JWT・実 Security フィルタ・実 Facade/Service・Testcontainers MySQL を通す。fixture はテスト TX 内で作り rollback する。
 * {@code target_user_ids} は JSON 列なので、構文として壊れた文字列は入らない。「壊れた値」は数値配列として読めない JSON
 * （オブジェクト）で代表させる（構文の壊れた文字列は {@code ShiftSwapServiceTest} で固定する）。</p>
 */
@AutoConfigureMockMvc(print = MockMvcPrint.NONE, addFilters = true)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261223-1753: 指名した交代依頼は指名された人だけが承諾できる（実Security）")
class ShiftSwapAcceptDesignationContractIT extends AbstractMySqlIntegrationTest {

    private static final String SWAPS = "/api/v1/shifts/swap-requests";
    private static final long ABSENT_ID = Long.MAX_VALUE;

    enum Actor {
        ADMIN, DEPUTY_WITH, DEPUTY_WITHOUT, MEMBER, SUPPORTER, USER_ROLES_ONLY_ADMIN,
        OTHER_ADMIN, OUTSIDER, SYSTEM_ADMIN, REQUESTER
    }

    /** PUBLISHED は publishedAt 必須（CHECK 制約）。公開履歴なしの ARCHIVED が未公開 ARCHIVED。 */
    enum Fixture {
        DRAFT(ShiftScheduleStatus.DRAFT, false, true),
        ARCHIVED_UNPUBLISHED(ShiftScheduleStatus.ARCHIVED, false, true),
        COLLECTING(ShiftScheduleStatus.COLLECTING, false, false),
        ADJUSTING(ShiftScheduleStatus.ADJUSTING, false, false),
        PUBLISHED(ShiftScheduleStatus.PUBLISHED, true, false),
        ARCHIVED_PUBLISHED(ShiftScheduleStatus.ARCHIVED, true, false);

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
     * 宛先の形。S1/S2 は操作者を指名（S2 は第三者 B1 も指名）、NOT_* は操作者を含まない指名、SN_* は誰も承諾できない
     * SPECIFIC、OC_* は全体募集（{@code recipientMode} と {@code isOpenCall} のどちらか一方でも全体募集とみなす）。
     */
    enum Designation {
        S1(true, false), S2(true, false), NOT_S1(false, false), NOT_S2(false, false),
        SN_NULL(false, false), SN_EMPTY(false, false), SN_BROKEN(false, false),
        OC(false, true), OC_LEGACY_FLAG_ONLY(false, true), OC_MODE_ONLY(false, true);

        final boolean designatesActor;
        final boolean openCall;

        Designation(boolean designatesActor, boolean openCall) {
            this.designatesActor = designatesActor;
            this.openCall = openCall;
        }

        boolean acceptable() {
            return designatesActor || openCall;
        }
    }

    record Expect(int status, String code) {
        static Expect ok() {
            return new Expect(200, null);
        }

        static Expect error(int status, String code) {
            return new Expect(status, code);
        }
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
    @PersistenceContext private EntityManager em;

    private final Map<Actor, Long> actors = new EnumMap<>(Actor.class);
    private final Map<Fixture, Long> schedules = new EnumMap<>(Fixture.class);
    /** 指名の第三者（同チームの一般メンバー。どの表の操作者にもならない）。 */
    private Long bystander1;
    private Long bystander2;
    private TeamOrgFixtureHelper.CommittedTeam committedTeam;
    private Long teamId;
    private String teamSlug;
    private int slotSeq;

    @BeforeEach
    void setUp() {
        committedTeam = TeamOrgFixtureHelper.commitTeam(fixtureTransactionManager, em, "指名承諾チーム");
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
        MembershipTestHelper.insertMembership(em, id(Actor.OTHER_ADMIN), ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, id(Actor.ADMIN), "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, id(Actor.DEPUTY_WITH), "DEPUTY_ADMIN", teamId, null);
        MembershipTestHelper.grantTeamDeputyPermission(em, id(Actor.DEPUTY_WITH), teamId, "MANAGE_SHIFTS");
        MembershipTestHelper.insertUserRole(em, id(Actor.DEPUTY_WITHOUT), "DEPUTY_ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, id(Actor.USER_ROLES_ONLY_ADMIN), "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, id(Actor.OTHER_ADMIN), "ADMIN", otherTeamId, null);
        MembershipTestHelper.insertUserRole(em, id(Actor.SYSTEM_ADMIN), "SYSTEM_ADMIN", null, null);
        for (Fixture fixture : Fixture.values()) {
            schedules.put(fixture, scheduleRepository.save(ShiftScheduleEntity.builder()
                    .teamId(teamId).title("指名の承諾 " + fixture)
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
    // 承諾の表: 主体 × 6 状態 × 宛先の形
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 承諾の期待応答（陣立て書の AC 表）。
     *
     * @param toggle チームの閲覧切替（MANAGE_SHIFTS 無しの DEPUTY_ADMIN に閲覧を許すか）
     */
    static Expect expectedAccept(Actor actor, Fixture fixture, Designation designation, boolean toggle) {
        Expect notFound = Expect.error(404, "SHIFT_005");
        Expect forbidden = Expect.error(403, "COMMON_002");
        boolean viewer = switch (actor) {
            case ADMIN, DEPUTY_WITH -> true;
            case DEPUTY_WITHOUT -> toggle;
            default -> false;
        };
        return switch (actor) {
            case REQUESTER -> Expect.error(400, "SHIFT_016");
            // CMP-261224-1608（Q3 是）: SUPPORTER・user_roles のみの ADMIN も閲覧できない人として不在と同一の 404。
            case OTHER_ADMIN, OUTSIDER, SYSTEM_ADMIN, SUPPORTER, USER_ROLES_ONLY_ADMIN -> notFound;
            case ADMIN, DEPUTY_WITH, DEPUTY_WITHOUT, MEMBER -> {
                if (!viewer && fixture.hidden) {
                    yield notFound;
                }
                if (designation.acceptable()) {
                    yield Expect.ok();
                }
                yield viewer ? forbidden : notFound;
            }
        };
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Actor.class)
    @DisplayName("AC 表: 承諾は主体 × 6 状態 × 宛先の形で期待表どおり。404 は不在 swapId と status・本文・Content-Type が一致し、拒否は DB を変えない（閲覧切替 OFF）")
    void 承諾の応答が期待表どおり_切替OFF(Actor actor) throws Exception {
        assertAcceptMatrix(actor, false);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"DEPUTY_WITHOUT", "MEMBER", "SUPPORTER", "ADMIN"})
    @DisplayName("AC 表: 閲覧切替 ON では MANAGE_SHIFTS 無しの DEPUTY_ADMIN だけが閲覧者になり、指名外は 403（未公開でも）・指名/全体募集は 200")
    void 承諾の応答が期待表どおり_切替ON(Actor actor) throws Exception {
        setDeputyViewToggle(true);
        assertAcceptMatrix(actor, true);
    }

    private void assertAcceptMatrix(Actor actor, boolean toggle) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Fixture fixture : Fixture.values()) {
            for (Designation designation : Designation.values()) {
                Long swapId = pendingSwap(fixture, designation, id(actor));
                Expect expect = expectedAccept(actor, fixture, designation, toggle);
                String label = actor + " × " + fixture + " × " + designation + " (toggle=" + toggle + ")";
                Map<String, String> before = snapshot();
                MvcResult actual = perform(actor, accept(swapId));
                softly.assertThat(actual.getResponse().getStatus()).as(label + " status: " + body(actual))
                        .isEqualTo(expect.status());
                if (expect.code() != null) {
                    softly.assertThat(code(actual)).as(label + " code").isEqualTo(expect.code());
                    softly.assertThat(snapshot()).as(label + " 拒否は DB（全列・件数）を変えない").isEqualTo(before);
                } else {
                    ShiftSwapRequestEntity after = reload(swapId);
                    softly.assertThat(after.getStatus()).as(label + " ACCEPTED").isEqualTo(SwapRequestStatus.ACCEPTED);
                    softly.assertThat(after.getAccepterId()).as(label + " 受諾者は本人").isEqualTo(id(actor));
                }
                if (expect.status() == 404) {
                    assertSameAsAbsent(softly, actual, perform(actor, accept(ABSENT_ID)), label);
                }
            }
        }
        softly.assertAll();
    }

    @Test
    @DisplayName("AC 表: 複数指名（S2）の各人が承諾でき、指名されていない同チームの一般メンバーは不在と同一の 404")
    void 複数指名の各人が承諾でき指名外は404() throws Exception {
        Long first = pendingSwap(Fixture.PUBLISHED, Designation.S2, bystander1);
        Long second = pendingSwap(Fixture.PUBLISHED, Designation.S2, bystander1);
        // S2 = [bystander1, B1] のうち B1 は bystander1 自身なので、2 人目の指名として MEMBER を足した依頼を別に作る。
        Long withMember = pendingSwapRaw(Fixture.PUBLISHED, false, "SPECIFIC",
                "[" + bystander1 + "," + id(Actor.MEMBER) + "]");
        assertThat(performAs(bystander1, accept(first)).getResponse().getStatus()).isEqualTo(200);
        assertThat(perform(Actor.MEMBER, accept(withMember)).getResponse().getStatus()).isEqualTo(200);
        Map<String, String> before = snapshot();
        MvcResult outsider = perform(Actor.MEMBER, accept(second));
        assertThat(outsider.getResponse().getStatus()).as(body(outsider)).isEqualTo(404);
        assertThat(code(outsider)).isEqualTo("SHIFT_005");
        assertThat(body(outsider)).isEqualTo(body(perform(Actor.MEMBER, accept(ABSENT_ID))));
        assertThat(snapshot()).isEqualTo(before);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 状態別: 指名外は状態の差（409）で実在を読ませない
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SwapRequestStatus.class, names = {"ACCEPTED", "APPROVED", "REJECTED", "CANCELLED"})
    @DisplayName("状態別: PENDING 以外の依頼は、指名された人・全体募集は 409 SHIFT_013、指名外の一般メンバーは不在と同一の 404、指名外の管理者は 403。いずれも DB 不変")
    void PENDING以外の依頼の承諾(SwapRequestStatus status) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Fixture fixture : List.of(Fixture.PUBLISHED, Fixture.COLLECTING)) {
            for (Designation designation : Designation.values()) {
                for (Actor actor : List.of(Actor.MEMBER, Actor.ADMIN)) {
                    Long swapId = settledSwap(fixture, designation, id(actor), status);
                    Expect expect = designation.acceptable() ? Expect.error(409, "SHIFT_013")
                            : actor == Actor.ADMIN ? Expect.error(403, "COMMON_002") : Expect.error(404, "SHIFT_005");
                    String label = actor + " × " + fixture + " × " + designation + " × " + status;
                    Map<String, String> before = snapshot();
                    MvcResult actual = perform(actor, accept(swapId));
                    softly.assertThat(actual.getResponse().getStatus()).as(label + ": " + body(actual))
                            .isEqualTo(expect.status());
                    softly.assertThat(code(actual)).as(label + " code").isEqualTo(expect.code());
                    softly.assertThat(snapshot()).as(label + " DB 不変").isEqualTo(before);
                    if (expect.status() == 404) {
                        assertSameAsAbsent(softly, actual, perform(actor, accept(ABSENT_ID)), label);
                    }
                }
            }
        }
        softly.assertAll();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 承認時の指名確認（マスター裁可 2026-12-23）
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Designation.class, names = {"NOT_S1", "NOT_S2", "SN_NULL", "SN_EMPTY", "SN_BROKEN"})
    @DisplayName("承認時: 指名されていない人が承諾した ACCEPTED（是正前の既存データ）は、ADMIN・権限付き DEPUTY の APPROVE を 403 COMMON_002 で拒否し、依頼・枠の担当・割当履歴を変えない。REJECT はできる")
    void 指名外の受諾は承認できず却下はできる(Designation designation) throws Exception {
        Long slotId = newSlot(Fixture.PUBLISHED);
        Long swapId = acceptedSwap(slotId, designation, id(Actor.MEMBER));
        SoftAssertions softly = new SoftAssertions();
        for (Actor admin : List.of(Actor.ADMIN, Actor.DEPUTY_WITH)) {
            Map<String, String> before = approvalSnapshot(slotId);
            MvcResult actual = perform(admin, resolve(swapId, "APPROVE"));
            softly.assertThat(actual.getResponse().getStatus()).as(admin + " APPROVE: " + body(actual)).isEqualTo(403);
            softly.assertThat(code(actual)).as(admin + " APPROVE code").isEqualTo("COMMON_002");
            softly.assertThat(approvalSnapshot(slotId)).as(admin + " 依頼・担当・割当履歴は不変").isEqualTo(before);
        }
        softly.assertAll();
        MvcResult rejected = perform(Actor.ADMIN, resolve(swapId, "REJECT"));
        assertThat(rejected.getResponse().getStatus()).as(body(rejected)).isEqualTo(200);
        assertThat(reload(swapId).getStatus()).isEqualTo(SwapRequestStatus.REJECTED);
        assertThat(assignedOf(slotId)).as("却下では担当は変わらない").isEqualTo("[" + id(Actor.REQUESTER) + "]");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Fixture.class, names = {"DRAFT", "ARCHIVED_UNPUBLISHED", "COLLECTING", "ADJUSTING"})
    @DisplayName("承認時（PUBLISHED 以外）: 指名されていない人が承諾した ACCEPTED の APPROVE は、閲覧できる管理者に 409 SHIFT_012 ではなく 403 COMMON_002 を返し、DB を変えない（指名の確認が業務 tx の状態確認より先）")
    void 未公開でも指名外の受諾の承認は403(Fixture fixture) throws Exception {
        Long slotId = newSlot(fixture);
        Long swapId = acceptedSwap(slotId, Designation.NOT_S1, id(Actor.MEMBER));
        // 対照: 同じシフト表で指名された人が受諾した依頼は、従来どおり公開前の承認として 409 SHIFT_012 になる
        Long designatedSwapId = acceptedSwap(newSlot(fixture), Designation.S1, id(Actor.MEMBER));
        SoftAssertions softly = new SoftAssertions();
        for (Actor admin : List.of(Actor.ADMIN, Actor.DEPUTY_WITH)) {
            Map<String, String> before = approvalSnapshot(slotId);
            MvcResult actual = perform(admin, resolve(swapId, "APPROVE"));
            softly.assertThat(actual.getResponse().getStatus()).as(admin + " APPROVE: " + body(actual)).isEqualTo(403);
            softly.assertThat(code(actual)).as(admin + " APPROVE code").isEqualTo("COMMON_002");
            softly.assertThat(approvalSnapshot(slotId)).as(admin + " 依頼・担当・割当履歴は不変").isEqualTo(before);
            softly.assertThat(reload(swapId).getStatus()).as(admin + " 状態は ACCEPTED のまま").isEqualTo(SwapRequestStatus.ACCEPTED);

            MvcResult designated = perform(admin, resolve(designatedSwapId, "APPROVE"));
            softly.assertThat(designated.getResponse().getStatus()).as(admin + " 対照 APPROVE: " + body(designated)).isEqualTo(409);
            softly.assertThat(code(designated)).as(admin + " 対照 APPROVE code").isEqualTo("SHIFT_012");
        }
        softly.assertAll();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Designation.class, names = {"S1", "S2", "OC", "OC_LEGACY_FLAG_ONLY", "OC_MODE_ONLY"})
    @DisplayName("承認時（対照）: 指名された人・全体募集の受諾は従来どおり APPROVE 200 で担当が受諾者へ移る")
    void 指名された受諾と全体募集の受諾は承認できる(Designation designation) throws Exception {
        Long slotId = newSlot(Fixture.PUBLISHED);
        Long swapId = acceptedSwap(slotId, designation, id(Actor.MEMBER));
        MvcResult actual = perform(Actor.ADMIN, resolve(swapId, "APPROVE"));
        assertThat(actual.getResponse().getStatus()).as(body(actual)).isEqualTo(200);
        assertThat(reload(swapId).getStatus()).isEqualTo(SwapRequestStatus.APPROVED);
        assertThat(assignedOf(slotId)).isEqualTo("[" + id(Actor.MEMBER) + "]");
    }

    // ═════════════════════════════════════════════════════════════════════
    // 一覧と承諾の集合一致
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"MEMBER", "DEPUTY_WITHOUT"})
    @DisplayName("集合一致: 一般メンバー（閲覧切替 OFF の権限なし DEPUTY を含む）の一覧の PENDING から申請者本人の依頼を除いた集合 ＝ 承諾が 200 になる依頼の集合")
    void 一覧のPENDINGと承諾できる依頼が一致する(Actor actor) throws Exception {
        Set<Long> created = new HashSet<>();
        for (Fixture fixture : Fixture.values()) {
            for (Designation designation : Designation.values()) {
                created.add(pendingSwap(fixture, designation, id(actor)));
            }
        }
        // 本人が申請した依頼（一覧には出るが承諾の対象ではない）。
        Long ownSwap = pendingSwapBy(Fixture.PUBLISHED, id(actor), true, "OPEN_CALL", null);
        created.add(ownSwap);
        em.flush();
        em.clear();

        Set<Long> listed = new HashSet<>();
        MvcResult list = perform(actor, get(SWAPS).param("teamId", teamId.toString()).param("status", "PENDING"));
        assertThat(list.getResponse().getStatus()).as(body(list)).isEqualTo(200);
        for (JsonNode node : objectMapper.readTree(body(list)).path("data")) {
            if (node.path("requesterId").asLong() != id(actor)) {
                listed.add(node.path("id").asLong());
            }
        }
        assertThat(listed).as("一覧にはこのテストで作った依頼だけが出る").isSubsetOf(created);

        Set<Long> acceptable = new HashSet<>();
        for (Long swapId : created) {
            if (perform(actor, accept(swapId)).getResponse().getStatus() == 200) {
                acceptable.add(swapId);
            }
        }
        assertThat(acceptable).as("一覧の PENDING（本人の依頼を除く）＝ 承諾できる依頼").isEqualTo(listed);
        assertThat(acceptable).as("対照: 公開側の指名・全体募集は承諾できる").isNotEmpty();
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private static void assertSameAsAbsent(SoftAssertions softly, MvcResult actual, MvcResult absent, String label)
            throws Exception {
        softly.assertThat(actual.getResponse().getStatus()).as(label + " status = 不在").isEqualTo(
                absent.getResponse().getStatus());
        softly.assertThat(body(actual)).as(label + " 本文 = 不在").isEqualTo(body(absent));
        softly.assertThat(actual.getResponse().getContentType()).as(label + " Content-Type = 不在")
                .isEqualTo(absent.getResponse().getContentType());
    }

    /** 申請者 REQUESTER の PENDING 依頼。宛先は {@code designation} を {@code actorId} から見た形にする。 */
    private Long pendingSwap(Fixture fixture, Designation designation, Long actorId) {
        return save(fixture, newSlot(fixture), designation, actorId, SwapRequestStatus.PENDING, null);
    }

    /** PENDING 以外の依頼（受諾者は第三者 bystander2。CANCELLED 等も同じ形）。 */
    private Long settledSwap(Fixture fixture, Designation designation, Long actorId, SwapRequestStatus status) {
        return save(fixture, newSlot(fixture), designation, actorId, status, bystander2);
    }

    /** {@code accepterId} が承諾済みの ACCEPTED 依頼（宛先は {@code designation} を受諾者から見た形）。 */
    private Long acceptedSwap(Long slotId, Designation designation, Long accepterId) {
        return save(null, slotId, designation, accepterId, SwapRequestStatus.ACCEPTED, accepterId);
    }

    private Long pendingSwapRaw(Fixture fixture, boolean isOpenCall, String recipientMode, String targetUserIds) {
        return pendingSwapBy(fixture, id(Actor.REQUESTER), isOpenCall, recipientMode, targetUserIds);
    }

    private Long pendingSwapBy(Fixture fixture, Long requesterId, boolean isOpenCall, String recipientMode,
                               String targetUserIds) {
        Long slotId = newSlot(fixture, requesterId);
        return swapRepository.save(ShiftSwapRequestEntity.builder()
                .slotId(slotId).requesterId(requesterId).status(SwapRequestStatus.PENDING)
                .reason("指名の試練").isOpenCall(isOpenCall).recipientMode(recipientMode)
                .targetUserIds(targetUserIds).build()).getId();
    }

    private Long save(Fixture fixture, Long slotId, Designation designation, Long actorId, SwapRequestStatus status,
                      Long accepterId) {
        boolean flag;
        String mode;
        String targets;
        switch (designation) {
            case S1 -> { flag = false; mode = "SPECIFIC"; targets = "[" + actorId + "]"; }
            case S2 -> { flag = false; mode = "SPECIFIC"; targets = "[" + actorId + "," + bystander1 + "]"; }
            case NOT_S1 -> { flag = false; mode = "SPECIFIC"; targets = "[" + bystander1 + "]"; }
            case NOT_S2 -> { flag = false; mode = "SPECIFIC"; targets = "[" + bystander1 + "," + bystander2 + "]"; }
            case SN_NULL -> { flag = false; mode = "SPECIFIC"; targets = null; }
            case SN_EMPTY -> { flag = false; mode = "SPECIFIC"; targets = "[]"; }
            case SN_BROKEN -> { flag = false; mode = "SPECIFIC"; targets = "{\"broken\": [" + actorId + "]}"; }
            case OC -> { flag = true; mode = "OPEN_CALL"; targets = null; }
            case OC_LEGACY_FLAG_ONLY -> { flag = true; mode = "SPECIFIC"; targets = null; }
            case OC_MODE_ONLY -> { flag = false; mode = "OPEN_CALL"; targets = null; }
            default -> throw new IllegalStateException(designation.name());
        }
        Long id = swapRepository.save(ShiftSwapRequestEntity.builder()
                .slotId(slotId).requesterId(id(Actor.REQUESTER)).accepterId(accepterId).status(status)
                .reason("指名の試練 " + fixture + " " + designation).isOpenCall(flag).recipientMode(mode)
                .targetUserIds(targets).build()).getId();
        em.flush();
        return id;
    }

    private Long newSlot(Fixture fixture) {
        return newSlot(fixture, id(Actor.REQUESTER));
    }

    /** 枠は依頼ごとに別日にする（承認で担当が移っても他の枠と時間が重ならない）。 */
    private Long newSlot(Fixture fixture, Long assignee) {
        slotSeq++;
        return slotRepository.save(ShiftSlotEntity.builder().scheduleId(schedules.get(fixture))
                .slotDate(LocalDate.of(2030, 1, 1).plusDays(slotSeq % 28))
                .startTime(LocalTime.of(9, 0)).endTime(LocalTime.of(18, 0))
                .requiredCount(2).assignedUserIds("[" + assignee + "]").build()).getId();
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

    private static MockHttpServletRequestBuilder accept(Long swapId) {
        return post(SWAPS + "/{id}/accept", swapId);
    }

    private MockHttpServletRequestBuilder resolve(Long swapId, String action) throws Exception {
        return post(SWAPS + "/{id}/resolve", swapId).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("action", action, "adminNote", "試練")));
    }

    /** 本チームのシフト表配下の行を全列そのまま文字列にする（拒否で 1 列でも変われば差が出る）。 */
    private Map<String, String> snapshot() {
        em.flush();
        em.clear();
        Map<String, String> result = new LinkedHashMap<>();
        result.put("shift_slots", rows("SELECT * FROM shift_slots WHERE schedule_id IN "
                + "(SELECT id FROM shift_schedules WHERE team_id = :tid) ORDER BY id", teamId));
        result.put("shift_swap_requests", rows("SELECT * FROM shift_swap_requests WHERE slot_id IN "
                + "(SELECT sl.id FROM shift_slots sl JOIN shift_schedules s ON s.id = sl.schedule_id "
                + "WHERE s.team_id = :tid) ORDER BY id", teamId));
        result.put("shift_swap_requests_total", String.valueOf(swapRepository.count()));
        return result;
    }

    /** 承認の拒否で変わってはならない行（依頼・枠の担当・割当履歴）。 */
    private Map<String, String> approvalSnapshot(Long slotId) {
        Map<String, String> result = snapshot();
        result.put("shift_assignments", rows("SELECT * FROM shift_assignments WHERE slot_id = :tid ORDER BY id", slotId));
        return result;
    }

    private String rows(String sql, Long param) {
        @SuppressWarnings("unchecked")
        List<Object> rows = em.createNativeQuery(sql).setParameter("tid", param).getResultList();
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
                .name("指名承諾チーム").slug("swdsg-" + UUID.randomUUID().toString().substring(0, 20))
                .template("sports").visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(true).build()).getId();
    }

    private Long id(Actor actor) {
        return actors.get(actor);
    }

    private MvcResult perform(Actor actor, MockHttpServletRequestBuilder builder) throws Exception {
        return performAs(id(actor), builder);
    }

    private MvcResult performAs(Long userId, MockHttpServletRequestBuilder builder) throws Exception {
        return mockMvc.perform(builder.header("Authorization", bearer(userId)).header("Accept-Language", "ja"))
                .andReturn();
    }

    private String bearer(Long id) {
        return "Bearer " + authTokenService.issueAccessToken(id, roleClaimResolver.resolveRoles(id),
                statusClaimResolver.isPendingParentalConsent(id));
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String code(MvcResult result) throws Exception {
        JsonNode error = objectMapper.readTree(body(result)).get("error");
        return error == null ? null : error.get("code").asText();
    }
}
