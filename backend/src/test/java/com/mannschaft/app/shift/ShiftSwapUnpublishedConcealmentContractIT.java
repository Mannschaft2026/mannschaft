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
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-260903-0701（試練）: 交代申請の作成を、未公開シフト表の枠について変更依頼の作成と同じ形に揃える。
 *
 * <p>「未公開」= DRAFT と、公開を経ずに ARCHIVED になったもの（{@code ShiftScheduleScope#isHidden()}）。
 * 閲覧権限（{@code ShiftManageAccessGate#canView}）の無い同チームの一般メンバー（と閲覧切替 OFF の MANAGE_SHIFTS 無し
 * DEPUTY_ADMIN）が未公開の枠へ交代を申請すると、不在の slotId と <b>status・本文 JSON 全体・Content-Type</b> が一致する
 * 404 {@code SHIFT_002} になる（是正前は 409 {@code SHIFT_012} で、不在の 404 との差から未公開シフト表の実在が読めた）。
 * 閲覧権限のある人は未公開でも 409 のまま、公開側（COLLECTING・ADJUSTING・公開済み ARCHIVED）は誰でも 409 のまま、
 * SUPPORTER と user_roles のみの ADMIN は全状態で 403 {@code COMMON_002}（D-2127-1）、越境は全状態で不在と同じ 404。</p>
 *
 * <p>あわせて、是正前（#4053 より前）に未公開シフト表の枠へ作れてしまった交代申請（既存データ）の扱いを固定する
 * （設計: {@code docs/features/F03.5_shift/05_unpublished_visibility.md} §3.7.4）。一覧は閲覧権限の無い人に未公開の枠の
 * 依頼を返さず、承諾・承認/却下・取消は申請者本人以外で閲覧権限の無い人に不在の swapId と同じ 404 {@code SHIFT_005}。</p>
 *
 * <p>番人 {@code ShiftUnpublishedReadConcealmentCoverageGuardTest} は {@link #COVERED_ENDPOINTS} を秘匿の検査表として読む。
 * 実 JWT・実 Security フィルタ・実 Facade/Service・Testcontainers MySQL を通す。fixture はテスト TX 内で作り rollback する。
 * status=null の fail-closed は DB の NOT NULL 制約の外なので Facade 単体テスト（{@code ShiftUnpublishedReadConcealmentFacadeTest}）で固定する。</p>
 */
@AutoConfigureMockMvc(print = MockMvcPrint.NONE, addFilters = true)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260903-0701: 未公開シフト表の枠への交代申請の存在秘匿（実Security）")
class ShiftSwapUnpublishedConcealmentContractIT extends AbstractMySqlIntegrationTest {

    private static final String SWAPS = "/api/v1/shifts/swap-requests";
    private static final long ABSENT_ID = Long.MAX_VALUE;

    /**
     * 番人の分類表（本 IT が未公開の秘匿を検査する EP。method と path は Controller の宣言どおり）。
     * 作成（POST）は不在と同じ 404、一覧（GET ?teamId）は閲覧権限の無い人に未公開の枠の依頼を含めないことを検査する。
     */
    static final List<String> COVERED_ENDPOINTS = List.of("POST " + SWAPS, "GET " + SWAPS);

    enum Actor {
        ADMIN, DEPUTY_WITH, DEPUTY_WITHOUT, MEMBER, MEMBER2, SUPPORTER, USER_ROLES_ONLY_ADMIN,
        OTHER_ADMIN, OUTSIDER, SYSTEM_ADMIN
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

    /** 期待応答（code は成功時 null）。 */
    record Expect(int status, String code) {
        static Expect ok(int status) {
            return new Expect(status, null);
        }

        static Expect error(int status, String code) {
            return new Expect(status, code);
        }

        boolean concealed() {
            return status == 404;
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
    @PersistenceContext private EntityManager em;

    private final Map<Actor, Long> actors = new EnumMap<>(Actor.class);
    private final Map<Fixture, Long> schedules = new EnumMap<>(Fixture.class);
    /** 既存データ: 一般メンバー MEMBER の全体募集（PENDING）。是正前に未公開の枠へ作れた想定。 */
    private final Map<Fixture, Long> pendingSwaps = new EnumMap<>(Fixture.class);
    /** 既存データ: MEMBER の依頼を MEMBER2 が承諾済み（ACCEPTED）。承認・却下の対象。 */
    private final Map<Fixture, Long> acceptedSwaps = new EnumMap<>(Fixture.class);
    private Long teamId;
    private String teamSlug;

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_SHIFT_ENABLED");
        teamId = saveTeam();
        teamSlug = teamRepository.findById(teamId).orElseThrow().getSlug();
        Long otherTeamId = saveTeam();
        for (Actor actor : Actor.values()) {
            long id = UUID.randomUUID().getMostSignificantBits() & Long.MAX_VALUE;
            MembershipTestHelper.insertActiveUser(em, id);
            actors.put(actor, id);
        }
        for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_WITH, Actor.DEPUTY_WITHOUT, Actor.MEMBER, Actor.MEMBER2)) {
            MembershipTestHelper.insertMembership(em, id(actor), ScopeType.TEAM, teamId, RoleKind.MEMBER);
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
            ShiftScheduleEntity schedule = scheduleRepository.save(ShiftScheduleEntity.builder()
                    .teamId(teamId).title("交代申請の存在秘匿 " + fixture)
                    .periodType(ShiftPeriodType.WEEKLY)
                    .startDate(LocalDate.of(2030, 1, 1)).endDate(LocalDate.of(2030, 1, 7))
                    .status(fixture.status)
                    .publishedAt(fixture.published ? LocalDateTime.of(2030, 1, 1, 9, 0) : null)
                    .createdBy(id(Actor.ADMIN)).build());
            schedules.put(fixture, schedule.getId());
            Long existingSlot = slot(fixture, id(Actor.MEMBER));
            pendingSwaps.put(fixture, swapRepository.save(ShiftSwapRequestEntity.builder()
                    .slotId(existingSlot).requesterId(id(Actor.MEMBER)).status(SwapRequestStatus.PENDING)
                    .reason("既存の全体募集 " + fixture).isOpenCall(true).recipientMode("OPEN_CALL").build()).getId());
            ShiftSwapRequestEntity accepted = ShiftSwapRequestEntity.builder()
                    .slotId(existingSlot).requesterId(id(Actor.MEMBER)).status(SwapRequestStatus.PENDING)
                    .reason("既存の承諾済み " + fixture).isOpenCall(true).recipientMode("OPEN_CALL").build();
            accepted.accept(id(Actor.MEMBER2));
            acceptedSwaps.put(fixture, swapRepository.save(accepted).getId());
        }
        em.flush();
        em.clear();
        assertThat(slotRepository.findById(ABSENT_ID)).isEmpty();
        assertThat(swapRepository.findById(ABSENT_ID)).isEmpty();
    }

    @AfterTransaction
    void 機能フラグのキャッシュをrollback後に戻す() {
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 作成: 主体 × 6 状態 × 担当/担当外
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 作成の期待応答（AC-1〜AC-4）。
     *
     * @param assigned         申請者本人が枠の担当か
     * @param deputyViewToggle チームの閲覧切替（MANAGE_SHIFTS 無しの DEPUTY_ADMIN に閲覧を許すか）
     */
    static Expect expectedCreate(Actor actor, Fixture fixture, boolean assigned, boolean deputyViewToggle) {
        Expect notFound = Expect.error(404, "SHIFT_002");
        Expect forbidden = Expect.error(403, "COMMON_002");
        // 業務資格（PUBLISHED・本人担当）。閲覧権限の有無と関係なく、公開側と閲覧者はこの判定に届く。
        Expect eligibility = fixture != Fixture.PUBLISHED ? Expect.error(409, "SHIFT_012")
                : assigned ? Expect.ok(201) : Expect.error(403, "SHIFT_019");
        return switch (actor) {
            case OTHER_ADMIN, OUTSIDER, SYSTEM_ADMIN -> notFound;
            case USER_ROLES_ONLY_ADMIN, SUPPORTER -> forbidden;
            case ADMIN, DEPUTY_WITH -> eligibility;
            case DEPUTY_WITHOUT -> deputyViewToggle || !fixture.hidden ? eligibility : notFound;
            case MEMBER, MEMBER2 -> fixture.hidden ? notFound : eligibility;
        };
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Actor.class)
    @DisplayName("AC-1〜AC-4: 作成は主体 × 6 状態 × 担当/担当外で期待表どおり。404 は不在 slotId と status・本文 JSON 全体・Content-Type が一致し、拒否は DB を変えない（閲覧切替 OFF）")
    void 作成の応答が期待表どおり_切替OFF(Actor actor) throws Exception {
        assertCreateMatrix(actor, false);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"DEPUTY_WITHOUT", "MEMBER", "SUPPORTER", "ADMIN"})
    @DisplayName("AC-2: 閲覧切替 ON では MANAGE_SHIFTS 無しの DEPUTY_ADMIN だけが閲覧者になり未公開でも 409 SHIFT_012、他の主体は変わらない")
    void 作成の応答が期待表どおり_切替ON(Actor actor) throws Exception {
        setDeputyViewToggle(true);
        assertCreateMatrix(actor, true);
    }

    private void assertCreateMatrix(Actor actor, boolean toggle) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Fixture fixture : Fixture.values()) {
            for (boolean assigned : new boolean[]{true, false}) {
                Long other = actor == Actor.MEMBER2 ? id(Actor.MEMBER) : id(Actor.MEMBER2);
                Long slotId = slot(fixture, assigned ? id(actor) : other);
                Expect expect = expectedCreate(actor, fixture, assigned, toggle);
                String label = actor + " × " + fixture + " × " + (assigned ? "担当" : "担当外") + " (toggle=" + toggle + ")";
                Map<String, String> before = snapshot();
                MvcResult actual = perform(actor, create(slotId));
                softly.assertThat(actual.getResponse().getStatus()).as(label + " status: " + body(actual))
                        .isEqualTo(expect.status());
                if (expect.code() != null) {
                    softly.assertThat(code(actual)).as(label + " code").isEqualTo(expect.code());
                    softly.assertThat(snapshot()).as(label + " 拒否は DB（全列・件数）を変えない").isEqualTo(before);
                } else {
                    softly.assertThat(swapCount(slotId, id(actor))).as(label + " 本人を申請者として 1 件保存").isEqualTo(1L);
                }
                if (expect.concealed()) {
                    assertSameAsAbsent(softly, actual, perform(actor, create(ABSENT_ID)), label);
                }
            }
        }
        softly.assertAll();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("AC-1: 一般メンバーの未公開への申請は、全体募集・個別指名のどちらでも不在と同じ 404")
    void 未公開への申請は募集モードに依らず404(boolean openCall) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Fixture fixture : List.of(Fixture.DRAFT, Fixture.ARCHIVED_UNPUBLISHED)) {
            Long slotId = slot(fixture, id(Actor.MEMBER));
            Map<String, String> before = snapshot();
            MvcResult actual = perform(Actor.MEMBER, create(slotId, openCall));
            softly.assertThat(actual.getResponse().getStatus()).as(fixture + " status").isEqualTo(404);
            softly.assertThat(code(actual)).as(fixture + " code").isEqualTo("SHIFT_002");
            assertSameAsAbsent(softly, actual, perform(Actor.MEMBER, create(ABSENT_ID, openCall)), fixture.name());
            softly.assertThat(snapshot()).as(fixture + " DB 不変").isEqualTo(before);
        }
        softly.assertAll();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 既存データ（是正前に未公開の枠へ作れた交代申請）の扱い（AC-7）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-7 一覧: 閲覧権限の無い一般メンバー（申請者本人・全体募集の相手）には未公開の枠の依頼を返さない。公開側は従来どおり")
    void 一覧は閲覧権限の無い人に未公開の枠の依頼を返さない() throws Exception {
        for (Actor actor : List.of(Actor.MEMBER, Actor.MEMBER2, Actor.DEPUTY_WITHOUT)) {
            List<Long> ids = listIds(actor);
            for (Fixture fixture : Fixture.values()) {
                if (fixture.hidden) {
                    assertThat(ids).as(actor + " × " + fixture + " は返さない")
                            .doesNotContain(pendingSwaps.get(fixture), acceptedSwaps.get(fixture));
                } else {
                    assertThat(ids).as(actor + " × " + fixture + " は従来どおり返す")
                            .contains(pendingSwaps.get(fixture), acceptedSwaps.get(fixture));
                }
            }
        }
    }

    @Test
    @DisplayName("AC-7 一覧: 閲覧権限のある人（ADMIN・権限付き DEPUTY・閲覧切替 ON の権限なし DEPUTY）は未公開の枠の依頼も全件見られる")
    void 一覧は閲覧権限のある人には全件() throws Exception {
        List<Long> all = new ArrayList<>(pendingSwaps.values());
        all.addAll(acceptedSwaps.values());
        assertThat(listIds(Actor.ADMIN)).containsAll(all);
        assertThat(listIds(Actor.DEPUTY_WITH)).containsAll(all);
        setDeputyViewToggle(true);
        assertThat(listIds(Actor.DEPUTY_WITHOUT)).containsAll(all);
    }

    @ParameterizedTest
    @EnumSource(value = SwapRequestStatus.class, names = {"PENDING", "ACCEPTED"})
    @DisplayName("AC-7 一覧（status 指定）: 閲覧権限の無い一般メンバーには、公開側の該当ステータスの依頼だけを返し、未公開の枠の依頼は返さない")
    void 状態指定の一覧も閲覧権限の無い人に未公開の枠の依頼を返さない(SwapRequestStatus status) throws Exception {
        Map<Fixture, Long> matching = status == SwapRequestStatus.PENDING ? pendingSwaps : acceptedSwaps;
        Map<Fixture, Long> other = status == SwapRequestStatus.PENDING ? acceptedSwaps : pendingSwaps;
        List<Long> ids = listIds(Actor.MEMBER2, status);
        List<Long> expected = new ArrayList<>();
        for (Fixture fixture : Fixture.values()) {
            if (!fixture.hidden) {
                expected.add(matching.get(fixture));
            }
        }
        assertThat(ids).as("公開側の " + status + " の依頼だけ").containsExactlyInAnyOrderElementsOf(expected);
        for (Fixture fixture : Fixture.values()) {
            assertThat(ids).as(fixture + " の別ステータスの依頼は返さない").doesNotContain(other.get(fixture));
            if (fixture.hidden) {
                assertThat(ids).as(fixture + " の依頼は返さない").doesNotContain(matching.get(fixture));
            }
        }
    }

    @Test
    @DisplayName("AC-7 一覧（status 指定）: 閲覧者（ADMIN）は status を指定しても未公開の枠の依頼を見られる")
    void 状態指定の一覧も閲覧者には未公開の枠の依頼を返す() throws Exception {
        assertThat(listIds(Actor.ADMIN, SwapRequestStatus.PENDING))
                .contains(pendingSwaps.get(Fixture.DRAFT), pendingSwaps.get(Fixture.ARCHIVED_UNPUBLISHED))
                .doesNotContain(acceptedSwaps.get(Fixture.DRAFT));
    }

    @ParameterizedTest
    @EnumSource(value = Fixture.class, names = {"DRAFT", "ARCHIVED_UNPUBLISHED"})
    @DisplayName("AC-7 承諾: 申請者以外で閲覧権限の無い一般メンバーは、未公開の枠の依頼を不在の swapId と同じ 404 SHIFT_005 で拒否され DB 不変")
    void 未公開の枠の依頼の承諾は一般メンバーに404(Fixture fixture) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        // CMP-261224-1608（M1/M2）: SUPPORTER・user_roles のみの ADMIN も一覧で何も見えないので、不在と同じ 404（是正前は 403）。
        for (Actor actor : List.of(Actor.MEMBER2, Actor.DEPUTY_WITHOUT, Actor.OTHER_ADMIN, Actor.OUTSIDER, Actor.SYSTEM_ADMIN,
                Actor.SUPPORTER, Actor.USER_ROLES_ONLY_ADMIN)) {
            assertConcealedSwap(softly, actor, accept(pendingSwaps.get(fixture)), accept(ABSENT_ID), actor + " 承諾");
        }
        // 申請者本人の経路は親の状態に依存しない（従来どおり自己承諾の 400）。
        assertStatusWithoutMutation(softly, Actor.MEMBER, accept(pendingSwaps.get(fixture)), 400, "SHIFT_016", "本人の承諾");
        softly.assertAll();
    }

    @Test
    @DisplayName("AC-7 承諾: 公開側の一般メンバーと、閲覧権限のある管理者（未公開）は従来どおり承諾できる")
    void 承諾の従来経路() throws Exception {
        assertThat(perform(Actor.MEMBER2, accept(pendingSwaps.get(Fixture.COLLECTING))).getResponse().getStatus())
                .isEqualTo(200);
        assertThat(perform(Actor.ADMIN, accept(pendingSwaps.get(Fixture.DRAFT))).getResponse().getStatus())
                .isEqualTo(200);
    }

    @ParameterizedTest
    @EnumSource(value = Fixture.class, names = {"DRAFT", "ARCHIVED_UNPUBLISHED"})
    @DisplayName("AC-7 承認/却下・取消: 申請者以外で閲覧権限の無い一般メンバーは不在と同じ 404 SHIFT_005（公開側の関係者は 403 COMMON_002）。SUPPORTER・user_roles のみの ADMIN も 404（CMP-261224-1608）。本人は従来どおり")
    void 未公開の枠の依頼の承認と取消は一般メンバーに404(Fixture fixture) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        // CMP-261224-1608（M2）: SUPPORTER・user_roles のみの ADMIN も一覧で何も見えないので、不在と同じ 404（是正前は 403）。
        for (Actor actor : List.of(Actor.MEMBER2, Actor.DEPUTY_WITHOUT, Actor.OTHER_ADMIN, Actor.OUTSIDER, Actor.SYSTEM_ADMIN,
                Actor.SUPPORTER, Actor.USER_ROLES_ONLY_ADMIN)) {
            assertConcealedSwap(softly, actor, resolve(acceptedSwaps.get(fixture), "REJECT"),
                    resolve(ABSENT_ID, "REJECT"), actor + " 却下");
            assertConcealedSwap(softly, actor, cancel(pendingSwaps.get(fixture)), cancel(ABSENT_ID), actor + " 取消");
        }
        // 申請者本人: 承認/却下は従来どおり権限不足の 403（本人の経路は親の状態を読まない）。
        assertStatusWithoutMutation(softly, Actor.MEMBER, resolve(acceptedSwaps.get(fixture), "REJECT"), 403, "COMMON_002",
                "本人の却下");
        softly.assertAll();
        // 申請者本人の取消は従来どおり 204（本人の経路は親の状態を読まない）。一覧には出ないので画面からは取り消せないが、
        // API では ID 指定で取り消せ、PENDING は作成から 48 時間で ShiftCleanupBatchService#runSwapExpiryCancel が自動で取り消す。
        assertThat(perform(Actor.MEMBER, cancel(pendingSwaps.get(fixture))).getResponse().getStatus()).isEqualTo(204);
        assertThat(swapStatus(pendingSwaps.get(fixture))).isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("AC-7 承認/却下・取消: 公開側で一覧に出る関係者（全体募集の相手・受諾者）の一般メンバーは従来どおり 403 COMMON_002。一覧に出ない（関係のない）依頼は不在と同じ 404（CMP-261224-1608）")
    void 公開側の関係者の承認と取消は従来どおり403で関係のない依頼は404() throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Fixture fixture : Fixture.values()) {
            if (fixture.hidden) {
                continue;
            }
            assertStatusWithoutMutation(softly, Actor.MEMBER2, resolve(acceptedSwaps.get(fixture), "REJECT"), 403,
                    "COMMON_002", fixture + " 却下（受諾者）");
            assertStatusWithoutMutation(softly, Actor.MEMBER2, cancel(pendingSwaps.get(fixture)), 403, "COMMON_002",
                    fixture + " 取消（全体募集の相手）");
            // 対照: 宛先の無い SPECIFIC（誰も指名されていない他人の依頼）は MEMBER2 の一覧に出ない。
            Long unrelatedPending = unrelatedSwap(fixture, SwapRequestStatus.PENDING, null);
            Long unrelatedAccepted = unrelatedSwap(fixture, SwapRequestStatus.ACCEPTED, id(Actor.MEMBER));
            assertConcealedSwap(softly, Actor.MEMBER2, resolve(unrelatedAccepted, "REJECT"), resolve(ABSENT_ID, "REJECT"),
                    fixture + " 却下（関係のない依頼）");
            assertConcealedSwap(softly, Actor.MEMBER2, cancel(unrelatedPending), cancel(ABSENT_ID),
                    fixture + " 取消（関係のない依頼）");
        }
        softly.assertAll();
    }

    /** MEMBER2 に関係のない依頼（申請者は ADMIN、宛先の無い SPECIFIC。受諾者は MEMBER2 以外）。 */
    private Long unrelatedSwap(Fixture fixture, SwapRequestStatus status, Long accepterId) {
        Long id = swapRepository.save(ShiftSwapRequestEntity.builder()
                .slotId(slot(fixture, id(Actor.ADMIN))).requesterId(id(Actor.ADMIN)).accepterId(accepterId)
                .status(status).reason("関係のない依頼 " + fixture).isOpenCall(false).recipientMode("SPECIFIC").build())
                .getId();
        em.flush();
        return id;
    }

    @ParameterizedTest
    @EnumSource(value = Fixture.class, names = {"DRAFT", "ARCHIVED_UNPUBLISHED"})
    @DisplayName("AC-7 承認/却下・取消: 管理者は未公開の枠の依頼を却下・取消でき、承認は従来どおり 409 SHIFT_012。閲覧切替 ON の権限なし DEPUTY は 403 COMMON_002")
    void 未公開の枠の依頼は管理者が片付けられる(Fixture fixture) throws Exception {
        setDeputyViewToggle(true);
        SoftAssertions softly = new SoftAssertions();
        assertStatusWithoutMutation(softly, Actor.DEPUTY_WITHOUT, resolve(acceptedSwaps.get(fixture), "REJECT"), 403,
                "COMMON_002", "閲覧切替 ON の権限なし DEPUTY の却下");
        assertStatusWithoutMutation(softly, Actor.DEPUTY_WITHOUT, cancel(pendingSwaps.get(fixture)), 403,
                "COMMON_002", "閲覧切替 ON の権限なし DEPUTY の取消");
        assertStatusWithoutMutation(softly, Actor.ADMIN, resolve(acceptedSwaps.get(fixture), "APPROVE"), 409,
                "SHIFT_012", "管理者の承認");
        softly.assertAll();
        assertThat(perform(Actor.ADMIN, resolve(acceptedSwaps.get(fixture), "REJECT")).getResponse().getStatus())
                .isEqualTo(200);
        assertThat(swapStatus(acceptedSwaps.get(fixture))).isEqualTo("REJECTED");
        assertThat(perform(Actor.DEPUTY_WITH, cancel(pendingSwaps.get(fixture))).getResponse().getStatus())
                .isEqualTo(204);
        assertThat(swapStatus(pendingSwaps.get(fixture))).isEqualTo("CANCELLED");
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void assertConcealedSwap(SoftAssertions softly, Actor actor, MockHttpServletRequestBuilder actualRequest,
                                     MockHttpServletRequestBuilder absentRequest, String label) throws Exception {
        Map<String, String> before = snapshot();
        MvcResult actual = perform(actor, actualRequest);
        softly.assertThat(actual.getResponse().getStatus()).as(label + ": " + body(actual)).isEqualTo(404);
        softly.assertThat(code(actual)).as(label + " code").isEqualTo("SHIFT_005");
        softly.assertThat(snapshot()).as(label + " DB 不変").isEqualTo(before);
        assertSameAsAbsent(softly, actual, perform(actor, absentRequest), label);
    }

    private void assertStatusWithoutMutation(SoftAssertions softly, Actor actor, MockHttpServletRequestBuilder request,
                                             int expectedStatus, String expectedCode, String label) throws Exception {
        Map<String, String> before = snapshot();
        MvcResult actual = perform(actor, request);
        softly.assertThat(actual.getResponse().getStatus()).as(label + ": " + body(actual)).isEqualTo(expectedStatus);
        softly.assertThat(code(actual)).as(label + " code").isEqualTo(expectedCode);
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

    private MockHttpServletRequestBuilder create(Long slotId) throws Exception {
        return create(slotId, true);
    }

    private MockHttpServletRequestBuilder create(Long slotId, boolean openCall) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("slotId", slotId);
        body.put("reason", "存在秘匿の試練");
        body.put("openCall", openCall);
        if (!openCall) {
            body.put("targetUserIds", List.of(id(Actor.MEMBER2)));
        }
        return post(SWAPS).contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
    }

    private static MockHttpServletRequestBuilder accept(Long swapId) {
        return post(SWAPS + "/{id}/accept", swapId);
    }

    private MockHttpServletRequestBuilder resolve(Long swapId, String action) throws Exception {
        return post(SWAPS + "/{id}/resolve", swapId).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("action", action, "adminNote", "試練")));
    }

    private static MockHttpServletRequestBuilder cancel(Long swapId) {
        return delete(SWAPS + "/{id}", swapId);
    }

    private List<Long> listIds(Actor actor) throws Exception {
        return listIds(actor, null);
    }

    private List<Long> listIds(Actor actor, SwapRequestStatus status) throws Exception {
        MockHttpServletRequestBuilder request = get(SWAPS).param("teamId", teamId.toString());
        if (status != null) {
            request.param("status", status.name());
        }
        MvcResult result = perform(actor, request);
        assertThat(result.getResponse().getStatus()).as(actor + " 一覧: " + body(result)).isEqualTo(200);
        List<Long> ids = new ArrayList<>();
        objectMapper.readTree(body(result)).path("data").forEach(node -> ids.add(node.path("id").asLong()));
        return ids;
    }

    private Long slot(Fixture fixture, Long assignedUserId) {
        return slotRepository.save(ShiftSlotEntity.builder().scheduleId(schedules.get(fixture))
                .slotDate(LocalDate.of(2030, 1, 2)).startTime(LocalTime.of(9, 0)).endTime(LocalTime.of(18, 0))
                .requiredCount(2).assignedUserIds("[" + assignedUserId + "]").build()).getId();
    }

    /** 本チームのシフト表配下の行を全列そのまま文字列にする（拒否で 1 列でも変われば差が出る）。 */
    private Map<String, String> snapshot() {
        em.flush();
        em.clear();
        Map<String, String> result = new LinkedHashMap<>();
        result.put("shift_schedules", rows("SELECT * FROM shift_schedules WHERE team_id = :tid ORDER BY id"));
        result.put("shift_slots", rows("SELECT * FROM shift_slots WHERE schedule_id IN "
                + "(SELECT id FROM shift_schedules WHERE team_id = :tid) ORDER BY id"));
        result.put("shift_swap_requests", rows("SELECT * FROM shift_swap_requests WHERE slot_id IN "
                + "(SELECT sl.id FROM shift_slots sl JOIN shift_schedules s ON s.id = sl.schedule_id "
                + "WHERE s.team_id = :tid) ORDER BY id"));
        result.put("shift_swap_requests_total", String.valueOf(swapRepository.count()));
        return result;
    }

    private String rows(String sql) {
        @SuppressWarnings("unchecked")
        List<Object> rows = em.createNativeQuery(sql).setParameter("tid", teamId).getResultList();
        return rows.stream().map(r -> r instanceof Object[] cols ? Arrays.deepToString(cols) : String.valueOf(r))
                .toList().toString();
    }

    private long swapCount(Long slotId, Long requesterId) {
        em.flush();
        return ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM shift_swap_requests WHERE slot_id = :slot AND requester_id = :user")
                .setParameter("slot", slotId).setParameter("user", requesterId).getSingleResult()).longValue();
    }

    private String swapStatus(Long swapId) {
        em.flush();
        em.clear();
        return swapRepository.findById(swapId).orElseThrow().getStatus().name();
    }

    private void setDeputyViewToggle(boolean enabled) throws Exception {
        MvcResult result = perform(Actor.ADMIN, patch("/api/v1/teams/{slug}/shift-settings", teamSlug)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("deputyShiftViewEnabled", enabled))));
        assertThat(result.getResponse().getStatus()).as("閲覧切替の設定（前提）: " + body(result)).isEqualTo(200);
    }

    private Long saveTeam() {
        return teamRepository.saveAndFlush(TeamEntity.builder()
                .name("交代秘匿チーム").slug("swcncl-" + UUID.randomUUID().toString().substring(0, 20))
                .template("sports").visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(true).build()).getId();
    }

    private Long id(Actor actor) {
        return actors.get(actor);
    }

    private MvcResult perform(Actor actor, MockHttpServletRequestBuilder builder) throws Exception {
        return mockMvc.perform(builder.header("Authorization", bearer(actor)).header("Accept-Language", "ja"))
                .andReturn();
    }

    private String bearer(Actor actor) {
        Long id = id(actor);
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
