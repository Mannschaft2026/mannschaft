package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.RoleClaimResolver;
import com.mannschaft.app.auth.service.StatusClaimResolver;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftChangeRequestEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.repository.ShiftChangeRequestRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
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
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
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
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-260905-1630（試練）: シフトの参照系すべてで、未公開シフト表の 403/404 方針を揃える。
 *
 * <p>「未公開」= DRAFT と、公開を経ずに ARCHIVED になったもの（{@code ShiftScheduleScope#isHidden()}）。
 * 閲覧権限（{@code ShiftManageAccessGate#canView}）の無い同チームの一般メンバーには、未公開のシフト表を
 * 不在 ID と同じ 404 {@code SHIFT_001}（status・本文 JSON 全体・Content-Type が一致）で返す。
 * SUPPORTER と「user_roles のみの ADMIN」は状態に依らず従来の 403（D-2127-1）、越境・無所属・チームロール無しの
 * SYSTEM_ADMIN は全状態で 404。</p>
 *
 * <p>対象 EP（{@link Ep}。番人 {@code ShiftUnpublishedReadConcealmentCoverageGuardTest} がこの表と除外表で
 * shift の全 GET と変更依頼の作成を網羅させる）:</p>
 * <ol>
 *   <li>GET /requests?scheduleId（希望一覧）</li>
 *   <li>GET /requests/summary?scheduleId（希望提出サマリー）</li>
 *   <li>GET /schedules/{id}/assignment-runs（自動割当の履歴）</li>
 *   <li>GET /schedules/{id}/status-impact（アーカイブ影響件数。未公開の秘匿は action 不正の 400・状態不一致の 409 より先）</li>
 *   <li>GET /change-requests?scheduleId（変更依頼一覧）と POST /change-requests（作成。未公開には作れない）</li>
 * </ol>
 *
 * <p>実 JWT・実 Security フィルタ・実 Facade/Service・Testcontainers MySQL を通す。fixture はテスト TX 内で作り
 * rollback する。status=null の fail-closed は DB の NOT NULL 制約の外なので Facade 単体テストで固定する。</p>
 */
@AutoConfigureMockMvc(print = MockMvcPrint.NONE, addFilters = true)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260905-1630: 未公開シフト表の参照系の存在秘匿（実Security）")
class ShiftUnpublishedReadConcealmentContractIT extends AbstractMySqlIntegrationTest {

    private static final String SHIFTS = "/api/v1/shifts";
    private static final long ABSENT_ID = Long.MAX_VALUE;

    /**
     * 本 IT が秘匿を検査する EP（番人の分類表）。method と path は Controller の宣言どおり（クラスの
     * {@code @RequestMapping} とメソッドのマッピングの連結）。
     */
    enum Ep {
        REQUEST_LIST("GET", SHIFTS + "/requests"),
        REQUEST_SUMMARY("GET", SHIFTS + "/requests/summary"),
        ASSIGNMENT_RUNS("GET", SHIFTS + "/schedules/{scheduleId}/assignment-runs"),
        STATUS_IMPACT("GET", SHIFTS + "/schedules/{scheduleId}/status-impact"),
        CHANGE_REQUEST_LIST("GET", SHIFTS + "/change-requests"),
        CHANGE_REQUEST_CREATE("POST", SHIFTS + "/change-requests");

        final String method;
        final String path;

        Ep(String method, String path) {
            this.method = method;
            this.path = path;
        }
    }

    /** {@link Ep} 以外で本 IT が検査する ID 起点の EP（番人の分類表）。 */
    static final List<String> ID_BASED_ENDPOINTS = List.of(
            "GET " + SHIFTS + "/change-requests/{id}");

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

        boolean acceptsChangeRequest() {
            return this == COLLECTING || this == ADJUSTING;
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
    @Autowired private ShiftChangeRequestRepository changeRequestRepository;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @PersistenceContext private EntityManager em;

    private final Map<Actor, Long> actors = new EnumMap<>(Actor.class);
    private final Map<Fixture, Long> schedules = new EnumMap<>(Fixture.class);
    private final Map<Fixture, Long> memberChangeRequests = new EnumMap<>(Fixture.class);
    private Long teamId;
    private String teamSlug;

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_SHIFT_ENABLED");
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_SHIFT_AUTO_ASSIGN_ENABLED");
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
                    .teamId(teamId).title("参照系存在秘匿 " + fixture)
                    .startDate(LocalDate.of(2030, 1, 1)).endDate(LocalDate.of(2030, 1, 7))
                    .status(fixture.status)
                    .publishedAt(fixture.published ? LocalDateTime.of(2030, 1, 1, 9, 0) : null)
                    .createdBy(id(Actor.ADMIN)).build());
            schedules.put(fixture, schedule.getId());
            // 既存データ: 一般メンバーの変更依頼（未公開になったシフト表にも残っている想定）。
            memberChangeRequests.put(fixture, changeRequestRepository.save(ShiftChangeRequestEntity.builder()
                    .scheduleId(schedule.getId()).requestType(ChangeRequestType.PRE_CONFIRM_EDIT)
                    .requestedBy(id(Actor.MEMBER)).reason("既存の依頼 " + fixture).build()).getId());
        }
        em.flush();
        em.clear();
        assertThat(scheduleRepository.findById(ABSENT_ID)).isEmpty();
        assertThat(changeRequestRepository.findById(ABSENT_ID)).isEmpty();
    }

    @AfterTransaction
    void 機能フラグのキャッシュをrollback後に戻す() {
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 期待値の表
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 主体 × 状態 × EP の期待応答。
     *
     * @param deputyViewToggle チームの閲覧切替（MANAGE_SHIFTS 無しの DEPUTY_ADMIN に閲覧を許すか）
     */
    static Expect expected(Actor actor, Fixture fixture, Ep ep, boolean deputyViewToggle) {
        Expect notFound = Expect.error(404, "SHIFT_001");
        Expect forbidden = Expect.error(403, "COMMON_002");
        Expect invalidStatus = Expect.error(409, "SHIFT_012");
        Expect createOrInvalid = fixture.acceptsChangeRequest() ? Expect.ok(201) : invalidStatus;
        return switch (actor) {
            case OTHER_ADMIN, OUTSIDER, SYSTEM_ADMIN -> notFound;
            case USER_ROLES_ONLY_ADMIN -> forbidden;
            case SUPPORTER -> switch (ep) {
                // SUPPORTER の変更依頼一覧は公開側で 200（自分の依頼）なので、未公開は不在と同じ 404 に揃える。
                case CHANGE_REQUEST_LIST -> fixture.hidden ? notFound : Expect.ok(200);
                default -> forbidden;
            };
            case ADMIN, DEPUTY_WITH -> switch (ep) {
                case REQUEST_LIST, REQUEST_SUMMARY, ASSIGNMENT_RUNS, CHANGE_REQUEST_LIST -> Expect.ok(200);
                case STATUS_IMPACT -> fixture == Fixture.PUBLISHED ? Expect.ok(200) : invalidStatus;
                case CHANGE_REQUEST_CREATE -> createOrInvalid;
            };
            case DEPUTY_WITHOUT -> deputyViewToggle
                    ? switch (ep) {
                        case REQUEST_LIST, REQUEST_SUMMARY, CHANGE_REQUEST_LIST -> Expect.ok(200);
                        case ASSIGNMENT_RUNS, STATUS_IMPACT -> forbidden;
                        case CHANGE_REQUEST_CREATE -> createOrInvalid;
                    }
                    : memberExpect(fixture, ep, notFound, forbidden, createOrInvalid);
            case MEMBER, MEMBER2 -> memberExpect(fixture, ep, notFound, forbidden, createOrInvalid);
        };
    }

    private static Expect memberExpect(Fixture fixture, Ep ep, Expect notFound, Expect forbidden,
                                       Expect createOrInvalid) {
        if (fixture.hidden) {
            return notFound;
        }
        return switch (ep) {
            case REQUEST_LIST, REQUEST_SUMMARY, ASSIGNMENT_RUNS, STATUS_IMPACT -> forbidden;
            case CHANGE_REQUEST_LIST -> Expect.ok(200);
            case CHANGE_REQUEST_CREATE -> createOrInvalid;
        };
    }

    static Stream<Arguments> actorEpCases() {
        return Stream.of(Actor.values()).flatMap(a -> Stream.of(Ep.values()).map(ep -> Arguments.of(a, ep)));
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC: 主体 × 状態 × EP の全網羅（閲覧切替 OFF＝既定）
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("actorEpCases")
    @DisplayName("AC-1〜AC-6: 6 状態の応答が期待表どおりで、404 は不在 ID と status・本文 JSON 全体・Content-Type が一致する（閲覧切替 OFF）")
    void 主体と状態とEPの応答が期待表どおり_切替OFF(Actor actor, Ep ep) throws Exception {
        assertMatrix(actor, ep, false);
    }

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("actorEpCases")
    @DisplayName("AC-7: 閲覧切替 ON では MANAGE_SHIFTS 無しの DEPUTY_ADMIN だけが閲覧の形になり（希望一覧・サマリー・変更依頼一覧は 200、履歴・影響件数は 403）、他の主体は変わらない")
    void 主体と状態とEPの応答が期待表どおり_切替ON(Actor actor, Ep ep) throws Exception {
        setDeputyViewToggle(true);
        assertMatrix(actor, ep, true);
    }

    private void assertMatrix(Actor actor, Ep ep, boolean toggle) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Fixture fixture : Fixture.values()) {
            Expect expect = expected(actor, fixture, ep, toggle);
            long before = changeRequestRepository.count();
            MvcResult actual = perform(actor, request(ep, schedules.get(fixture)));
            String label = actor + " × " + fixture + " × " + ep + " (toggle=" + toggle + ")";
            softly.assertThat(actual.getResponse().getStatus()).as(label + " status: " + body(actual))
                    .isEqualTo(expect.status());
            if (expect.code() != null) {
                softly.assertThat(code(actual)).as(label + " code").isEqualTo(expect.code());
            }
            if (ep == Ep.CHANGE_REQUEST_CREATE && expect.status() != 201) {
                softly.assertThat(changeRequestRepository.count()).as(label + " 拒否された作成で件数が変わらない")
                        .isEqualTo(before);
            }
            if (expect.concealed()) {
                MvcResult absent = perform(actor, request(ep, ABSENT_ID));
                assertSameAsAbsent(softly, actual, absent, label);
            }
        }
        softly.assertAll();
    }

    // ═════════════════════════════════════════════════════════════════════
    // status-impact: 未公開の秘匿は入力不正・状態不一致より先
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest
    @EnumSource(value = Fixture.class, names = {"DRAFT", "ARCHIVED_UNPUBLISHED"})
    @DisplayName("AC-8: 一般メンバーの未公開 status-impact は action 不正（400 相当）・状態不一致（409）でも不在と同じ 404")
    void 未公開のstatus_impactは入力不正や状態不一致より先に404(Fixture fixture) throws Exception {
        for (String action : new String[]{"BOGUS", "UNARCHIVE", "ARCHIVE"}) {
            MvcResult actual = perform(Actor.MEMBER, statusImpact(schedules.get(fixture), action));
            MvcResult absent = perform(Actor.MEMBER, statusImpact(ABSENT_ID, action));
            SoftAssertions softly = new SoftAssertions();
            softly.assertThat(actual.getResponse().getStatus()).as(fixture + " action=" + action).isEqualTo(404);
            assertSameAsAbsent(softly, actual, absent, fixture + " action=" + action);
            softly.assertAll();
        }
    }

    @Test
    @DisplayName("AC-8 対照: 管理者の action 不正は従来どおり 400、状態不一致は 409")
    void 管理者のstatus_impactの入力不正と状態不一致は従来どおり() throws Exception {
        MvcResult bogus = perform(Actor.ADMIN, statusImpact(schedules.get(Fixture.DRAFT), "BOGUS"));
        assertThat(bogus.getResponse().getStatus()).isEqualTo(400);
        MvcResult mismatch = perform(Actor.ADMIN, statusImpact(schedules.get(Fixture.DRAFT), "UNARCHIVE"));
        assertThat(mismatch.getResponse().getStatus()).isEqualTo(409);
        assertThat(code(mismatch)).isEqualTo("SHIFT_012");
    }

    // ═════════════════════════════════════════════════════════════════════
    // 変更依頼: 未公開シフト表に残っている既存データの扱い
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest
    @EnumSource(value = Fixture.class, names = {"DRAFT", "ARCHIVED_UNPUBLISHED"})
    @DisplayName("AC-9: 未公開シフト表に自分の依頼が残っていても、一般メンバーの一覧は不在と同じ 404（依頼の件数で実在を読ませない）")
    void 未公開シフト表の既存依頼は一覧に出さず404(Fixture fixture) throws Exception {
        MvcResult actual = perform(Actor.MEMBER, request(Ep.CHANGE_REQUEST_LIST, schedules.get(fixture)));
        MvcResult absent = perform(Actor.MEMBER, request(Ep.CHANGE_REQUEST_LIST, ABSENT_ID));
        SoftAssertions softly = new SoftAssertions();
        softly.assertThat(actual.getResponse().getStatus()).isEqualTo(404);
        assertSameAsAbsent(softly, actual, absent, fixture.name());
        softly.assertAll();
    }

    @ParameterizedTest
    @EnumSource(value = Fixture.class, names = {"DRAFT", "ARCHIVED_UNPUBLISHED"})
    @DisplayName("AC-10: 依頼者本人は未公開シフト表の自分の依頼を ID で参照（200）・取下げ（204）できる（本人の経路は親の状態に依存しない）")
    void 依頼者本人はIDで参照と取下げができる(Fixture fixture) throws Exception {
        Long requestId = memberChangeRequests.get(fixture);
        MvcResult detail = perform(Actor.MEMBER, get(SHIFTS + "/change-requests/{id}", requestId));
        assertThat(detail.getResponse().getStatus()).as(body(detail)).isEqualTo(200);
        MvcResult withdraw = perform(Actor.MEMBER, delete(SHIFTS + "/change-requests/{id}", requestId));
        assertThat(withdraw.getResponse().getStatus()).as(body(withdraw)).isEqualTo(204);
        em.flush();
        em.clear();
        assertThat(changeRequestRepository.findById(requestId).orElseThrow().getStatus())
                .isEqualTo(ChangeRequestStatus.WITHDRAWN);
    }

    @ParameterizedTest
    @EnumSource(value = Fixture.class, names = {"DRAFT", "ARCHIVED_UNPUBLISHED"})
    @DisplayName("AC-11: 閲覧権限の無い同チームの他メンバーには、未公開シフト表の依頼の詳細・審査・取下げをすべて不在 ID と同じ 404 SHIFT_030 で返し、DB を変えない")
    void 未公開シフト表の依頼は他メンバーにID起点でも404(Fixture fixture) throws Exception {
        Long requestId = memberChangeRequests.get(fixture);
        SoftAssertions softly = new SoftAssertions();
        for (Actor actor : List.of(Actor.MEMBER2, Actor.DEPUTY_WITHOUT)) {
            String fingerprint = changeRequestFingerprint(requestId);
            assertConcealedChangeRequest(softly, actor, get(SHIFTS + "/change-requests/{id}", requestId),
                    get(SHIFTS + "/change-requests/{id}", ABSENT_ID), "詳細");
            assertConcealedChangeRequest(softly, actor, review(requestId), review(ABSENT_ID), "審査");
            assertConcealedChangeRequest(softly, actor, delete(SHIFTS + "/change-requests/{id}", requestId),
                    delete(SHIFTS + "/change-requests/{id}", ABSENT_ID), "取下げ");
            softly.assertThat(changeRequestFingerprint(requestId)).as(actor + " DB 不変").isEqualTo(fingerprint);
        }
        softly.assertAll();
    }

    @Test
    @DisplayName("AC-11 対照: 公開側（COLLECTING）の他メンバーの審査は従来どおり 403 COMMON_002、取下げは 403 SHIFT_019")
    void 公開側の他メンバーの審査と取下げは従来どおり403() throws Exception {
        Long requestId = memberChangeRequests.get(Fixture.COLLECTING);
        MvcResult reviewed = perform(Actor.MEMBER2, review(requestId));
        assertThat(reviewed.getResponse().getStatus()).isEqualTo(403);
        assertThat(code(reviewed)).isEqualTo("COMMON_002");
        MvcResult withdrawn = perform(Actor.MEMBER2, delete(SHIFTS + "/change-requests/{id}", requestId));
        assertThat(withdrawn.getResponse().getStatus()).isEqualTo(403);
        assertThat(code(withdrawn)).isEqualTo("SHIFT_019");
    }

    @ParameterizedTest
    @EnumSource(value = Fixture.class, names = {"DRAFT", "ARCHIVED_UNPUBLISHED"})
    @DisplayName("AC-12: 未公開シフト表の依頼でも SUPPORTER は状態に依らず従来の 403（審査 COMMON_002・取下げ SHIFT_019）、詳細は 404 SHIFT_030")
    void 未公開シフト表の依頼でもSUPPORTERは従来どおり(Fixture fixture) throws Exception {
        Long requestId = memberChangeRequests.get(fixture);
        MvcResult reviewed = perform(Actor.SUPPORTER, review(requestId));
        assertThat(reviewed.getResponse().getStatus()).isEqualTo(403);
        assertThat(code(reviewed)).isEqualTo("COMMON_002");
        MvcResult withdrawn = perform(Actor.SUPPORTER, delete(SHIFTS + "/change-requests/{id}", requestId));
        assertThat(withdrawn.getResponse().getStatus()).isEqualTo(403);
        assertThat(code(withdrawn)).isEqualTo("SHIFT_019");
        MvcResult detail = perform(Actor.SUPPORTER, get(SHIFTS + "/change-requests/{id}", requestId));
        assertThat(detail.getResponse().getStatus()).isEqualTo(404);
        assertThat(code(detail)).isEqualTo("SHIFT_030");
    }

    @ParameterizedTest
    @EnumSource(value = Fixture.class, names = {"DRAFT", "ARCHIVED_UNPUBLISHED"})
    @DisplayName("AC-13: 閲覧切替 ON の権限なし DEPUTY は未公開シフト表の依頼の詳細を 200 で見られ、審査は 403 COMMON_002・取下げは 403 SHIFT_019（閲覧だけ広がる）")
    void 閲覧切替ONの権限なし副管理者は詳細だけ見られる(Fixture fixture) throws Exception {
        setDeputyViewToggle(true);
        Long requestId = memberChangeRequests.get(fixture);
        assertThat(perform(Actor.DEPUTY_WITHOUT, get(SHIFTS + "/change-requests/{id}", requestId))
                .getResponse().getStatus()).isEqualTo(200);
        MvcResult reviewed = perform(Actor.DEPUTY_WITHOUT, review(requestId));
        assertThat(reviewed.getResponse().getStatus()).isEqualTo(403);
        assertThat(code(reviewed)).isEqualTo("COMMON_002");
        MvcResult withdrawn = perform(Actor.DEPUTY_WITHOUT, delete(SHIFTS + "/change-requests/{id}", requestId));
        assertThat(withdrawn.getResponse().getStatus()).isEqualTo(403);
        assertThat(code(withdrawn)).isEqualTo("SHIFT_019");
    }

    @ParameterizedTest
    @EnumSource(value = Fixture.class, names = {"DRAFT", "ARCHIVED_UNPUBLISHED"})
    @DisplayName("AC-14: 管理者は未公開シフト表の依頼一覧（既存データを含む全件）と詳細を見られる")
    void 管理者は未公開シフト表の依頼を見られる(Fixture fixture) throws Exception {
        MvcResult list = perform(Actor.ADMIN, request(Ep.CHANGE_REQUEST_LIST, schedules.get(fixture)));
        assertThat(list.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(list)).contains("\"id\":" + memberChangeRequests.get(fixture));
        assertThat(perform(Actor.ADMIN, get(SHIFTS + "/change-requests/{id}", memberChangeRequests.get(fixture)))
                .getResponse().getStatus()).isEqualTo(200);
    }

    // ═════════════════════════════════════════════════════════════════════
    // helpers
    // ═════════════════════════════════════════════════════════════════════

    private void assertConcealedChangeRequest(SoftAssertions softly, Actor actor,
                                              MockHttpServletRequestBuilder actualRequest,
                                              MockHttpServletRequestBuilder absentRequest,
                                              String label) throws Exception {
        MvcResult actual = perform(actor, actualRequest);
        MvcResult absent = perform(actor, absentRequest);
        softly.assertThat(actual.getResponse().getStatus()).as(actor + " " + label + ": " + body(actual))
                .isEqualTo(404);
        softly.assertThat(code(actual)).as(actor + " " + label + " code").isEqualTo("SHIFT_030");
        assertSameAsAbsent(softly, actual, absent, actor + " " + label);
    }

    private static void assertSameAsAbsent(SoftAssertions softly, MvcResult actual, MvcResult absent, String label)
            throws Exception {
        softly.assertThat(actual.getResponse().getStatus()).as(label + " status = 不在").isEqualTo(
                absent.getResponse().getStatus());
        softly.assertThat(body(actual)).as(label + " 本文 = 不在").isEqualTo(body(absent));
        softly.assertThat(actual.getResponse().getContentType()).as(label + " Content-Type = 不在")
                .isEqualTo(absent.getResponse().getContentType());
    }

    private MockHttpServletRequestBuilder request(Ep ep, Long scheduleId) throws Exception {
        return switch (ep) {
            case REQUEST_LIST -> get(SHIFTS + "/requests").param("scheduleId", scheduleId.toString());
            case REQUEST_SUMMARY -> get(SHIFTS + "/requests/summary").param("scheduleId", scheduleId.toString());
            case ASSIGNMENT_RUNS -> get(SHIFTS + "/schedules/{id}/assignment-runs", scheduleId);
            case STATUS_IMPACT -> statusImpact(scheduleId, "ARCHIVE");
            case CHANGE_REQUEST_LIST -> get(SHIFTS + "/change-requests").param("scheduleId", scheduleId.toString());
            case CHANGE_REQUEST_CREATE -> {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("scheduleId", scheduleId);
                body.put("requestType", ChangeRequestType.PRE_CONFIRM_EDIT.name());
                body.put("reason", "参照系存在秘匿の作成");
                yield post(SHIFTS + "/change-requests").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body));
            }
        };
    }

    private static MockHttpServletRequestBuilder statusImpact(Long scheduleId, String action) {
        return get(SHIFTS + "/schedules/{id}/status-impact", scheduleId).param("action", action);
    }

    private MockHttpServletRequestBuilder review(Long requestId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("decision", ChangeRequestStatus.ACCEPTED.name());
        body.put("reviewComment", "審査");
        body.put("version", 0);
        return patch(SHIFTS + "/change-requests/{id}/review", requestId).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body));
    }

    private void setDeputyViewToggle(boolean enabled) throws Exception {
        MvcResult result = perform(Actor.ADMIN, patch("/api/v1/teams/{slug}/shift-settings", teamSlug)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("deputyShiftViewEnabled", enabled))));
        assertThat(result.getResponse().getStatus()).as("閲覧切替の設定（前提）: " + body(result)).isEqualTo(200);
    }

    private String changeRequestFingerprint(Long requestId) {
        em.flush();
        em.clear();
        ShiftChangeRequestEntity entity = changeRequestRepository.findById(requestId).orElseThrow();
        return entity.getStatus() + "/" + entity.getVersion() + "/" + entity.getReviewerId();
    }

    private Long saveTeam() {
        return teamRepository.saveAndFlush(TeamEntity.builder()
                .name("参照系秘匿チーム").slug("rdcncl-" + UUID.randomUUID().toString().substring(0, 20))
                .template("sports").visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(true).build()).getId();
    }

    private Long id(Actor actor) {
        return actors.get(actor);
    }

    private MvcResult perform(Actor actor, MockHttpServletRequestBuilder builder) throws Exception {
        return mockMvc.perform(builder.header("Authorization", bearer(actor))).andReturn();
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
