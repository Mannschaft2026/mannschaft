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
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261224-1608（試練）: シフト交代依頼の取消・承認/却下・承諾で、一覧でその依頼が見えない人に依頼の実在を読ませない。
 *
 * <p>是正前は {@code ShiftSwapFacade#resolveSwapRequest}・{@code #cancelSwapRequest}（申請者以外）が
 * {@code ShiftManageAccessGate#requireManageOrConceal} の作り分け（所属者は 403、越境は 404）に従っていた。所属者
 * （在籍、または user_roles の ADMIN/DEPUTY_ADMIN）であれば、一覧に出ない他人の依頼でも 403 {@code COMMON_002}、存在しない
 * 依頼は 404 {@code SHIFT_005} になり、この差から依頼の実在が読めた。承諾も SUPPORTER・user_roles のみの ADMIN/DEPUTY_ADMIN
 * には同じ差があった（{@code requireMemberOrConceal} の 403）。</p>
 *
 * <p>本 IT が固定する受け入れ条件（陣立て書の改訂節・マスター裁可 M1〜M5。P=公開側〔COLLECTING・ADJUSTING・PUBLISHED・
 * 公開済み ARCHIVED〕、H=未公開〔DRAFT・公開を経ない ARCHIVED〕。関係あり＝一覧〔{@code ShiftSwapService#listSwapRequests}〕に
 * 出る＝承諾者本人、全体募集〔{@code recipientMode=OPEN_CALL} か {@code isOpenCall=true}〕、自分が指名されている SPECIFIC）:</p>
 * <pre>
 * 主体（申請者以外）              承認/却下・他人の取消           承諾
 * ADMIN／MANAGE_SHIFTS 付き DEPUTY 業務の結果（従来どおり）        従来どおり（指名外は 403）
 * 閲覧切替 ON の権限なし DEPUTY    403 COMMON_002                  従来どおり（指名外は 403）
 * 一般メンバー・切替OFFの DEPUTY   P かつ関係あり 403／それ以外 404 承諾資格あり 200/409、無し 404（M1b: 是正前の指名外受諾者も 404）
 * SUPPORTER                       404（是正前 403）                404（是正前 403。M1）
 * user_roles のみの ADMIN/DEPUTY   404（是正前 403。M2）            404（是正前 403。M1/M2）
 * user_roles のみの GUEST          404                             404
 * 他チーム・部外者・SYSTEM_ADMIN   404                             404
 * 申請者本人                       従来どおり（在籍なら 403、取消は PENDING 204、親削除後も 204。M5）
 * </pre>
 * <p>403/404 の出し分けは依頼の状態（書込 5 状態と旧 OPEN_CALL 値）に依存しない。見えない人には Service の列挙値外 action の
 * 400・状態の 409 も返さない（認可が先）。404 は同じ主体の不在 swapId（{@link #ABSENT_ID}）と status・本文 JSON 全体・
 * Content-Type まで一致し、絶対値（404・{@code SHIFT_005}）も固定する（docs/security/01 §3.3.2）。拒否はすべて依頼・枠・
 * 割当履歴を変えない。</p>
 *
 * <p>期待値の根拠は一覧の実装: {@code ShiftSwapFacade#checkListAccessAndIsPrivileged}（canView なら全件、在籍かつ親チーム上限の
 * 内側で非 SUPPORTER なら関係分、それ以外 403）と {@code ShiftSwapService#listSwapRequests}（関係分は未公開を SQL で除き、
 * {@code isRelatedToUser} で絞る。status 指定なしなら状態を問わない）。</p>
 *
 * <p>{@code recipient_mode} は NOT NULL（V9）なので「旧行の isOpenCall=true かつ recipientMode=null」は DB に置けない。旧行は
 * {@code isOpenCall=true・recipientMode=SPECIFIC} で代表させる（null は単体テストの領分）。{@code target_user_ids} は JSON 列なので
 * 「壊れた値」は数値配列として読めない JSON で代表させる。実 JWT・実 Security フィルタ・実 Facade/Service・Testcontainers MySQL。
 * fixture はテスト TX 内で作り rollback する。判定の後の競合（TOCTOU）とクエリ本数は {@code ShiftTxFacadeRaceAndQueryIT} に置く。</p>
 */
@AutoConfigureMockMvc(print = MockMvcPrint.NONE, addFilters = true)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261224-1608: 交代依頼の取消・承認/却下・承諾は、一覧で見えない人に不在と同じ 404（実Security）")
class ShiftSwapCancelResolveConcealmentContractIT extends AbstractMySqlIntegrationTest {

    private static final String SWAPS = "/api/v1/shifts/swap-requests";
    private static final long ABSENT_ID = Long.MAX_VALUE;

    enum Actor {
        ADMIN, DEPUTY_WITH, DEPUTY_WITHOUT, MEMBER, SUPPORTER, USER_ROLES_ONLY_ADMIN, USER_ROLES_ONLY_DEPUTY,
        GUEST_ROLE_ONLY, OTHER_ADMIN, OUTSIDER, SYSTEM_ADMIN, REQUESTER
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
     * 関係の形（操作者 X から見た形。申請者は常に REQUESTER）。
     *
     * <ul>
     *   <li>OC: 全体募集。OC_LEGACY_FLAG_ONLY は isOpenCall だけが立つ旧行、OC_MODE_ONLY は recipientMode だけ</li>
     *   <li>S1: X だけを指名、S2: X と第三者を指名、NOT_S1: 第三者だけを指名</li>
     *   <li>SN_*: 誰も承諾できない SPECIFIC（宛先 null・空・壊れた値）。UNKNOWN_MODE: 未知の募集モードで宛先に X を含む</li>
     *   <li>ACCEPTER_ONLY: 第三者を指名した依頼を X が承諾済み（是正前の指名外受諾。X との関係は受諾者であることだけ）。
     *       受諾者を持つ状態（ACCEPTED・APPROVED・REJECTED）だけで作る</li>
     * </ul>
     */
    enum Shape {
        OC(true, "OPEN_CALL", false),
        OC_LEGACY_FLAG_ONLY(true, "SPECIFIC", false),
        OC_MODE_ONLY(false, "OPEN_CALL", false),
        S1(false, "SPECIFIC", true),
        S2(false, "SPECIFIC", true),
        NOT_S1(false, "SPECIFIC", false),
        SN_NULL(false, "SPECIFIC", false),
        SN_EMPTY(false, "SPECIFIC", false),
        SN_BROKEN(false, "SPECIFIC", false),
        UNKNOWN_MODE(false, "FUTURE_MODE", false),
        ACCEPTER_ONLY(false, "SPECIFIC", false);

        final boolean flag;
        final String mode;
        final boolean designatesActor;

        Shape(boolean flag, String mode, boolean designatesActor) {
            this.flag = flag;
            this.mode = mode;
            this.designatesActor = designatesActor;
        }

        boolean openCall() {
            return flag || "OPEN_CALL".equals(mode);
        }

        /** 操作者に承諾資格がある（全体募集か、操作者を指名）。 */
        boolean acceptableByActor() {
            return openCall() || designatesActor;
        }

        /** 一般メンバーの一覧に出る関係（承諾資格、または操作者が受諾者）。 */
        boolean relatedToActor() {
            return acceptableByActor() || this == ACCEPTER_ONLY;
        }

        /** 受諾者（ACCEPTER_ONLY は操作者、他は第三者 bystander2）に承諾資格があるか（承認時の指名確認）。 */
        boolean acceptableByAccepter() {
            return openCall();
        }

        boolean validWith(SwapRequestStatus status) {
            return this != ACCEPTER_ONLY || hasAccepter(status);
        }
    }

    enum Op {
        REJECT, APPROVE,
        /** Service の列挙値外の action（Controller の @NotNull は通る）。 */
        RESOLVE_UNKNOWN_ACTION,
        CANCEL, ACCEPT
    }

    record Expect(int status, String code) {
        static Expect ok(int status) {
            return new Expect(status, null);
        }

        static Expect error(int status, String code) {
            return new Expect(status, code);
        }

        boolean success() {
            return status < 400;
        }
    }

    private static final Expect NOT_FOUND = Expect.error(404, "SHIFT_005");
    private static final Expect FORBIDDEN = Expect.error(403, "COMMON_002");
    private static final Expect INVALID_SWAP_STATUS = Expect.error(409, "SHIFT_013");
    private static final Expect INVALID_SCHEDULE_STATUS = Expect.error(409, "SHIFT_012");

    /** 全状態（書込 5 状態と、読み出し互換のため残る旧 OPEN_CALL 値）。CLAIMED は OPEN_CALL を前提とする派生なので代表から外す。 */
    private static final List<SwapRequestStatus> ALL_STATUSES = List.of(SwapRequestStatus.PENDING,
            SwapRequestStatus.ACCEPTED, SwapRequestStatus.APPROVED, SwapRequestStatus.REJECTED,
            SwapRequestStatus.CANCELLED, SwapRequestStatus.OPEN_CALL);
    private static final List<SwapRequestStatus> FEW_STATUSES = List.of(SwapRequestStatus.PENDING,
            SwapRequestStatus.ACCEPTED, SwapRequestStatus.REJECTED);
    private static final List<Shape> ALL_SHAPES = List.of(Shape.values());
    private static final List<Shape> FEW_SHAPES = List.of(Shape.OC, Shape.S1, Shape.NOT_S1, Shape.ACCEPTER_ONLY);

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
    /** 指名・受諾の第三者（同チームの一般メンバー。どの表の操作者にもならない）。 */
    private Long bystander1;
    private Long bystander2;
    private Long teamId;
    private String teamSlug;
    private int slotSeq;

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_SHIFT_ENABLED");
        teamId = saveTeam(TeamEntity.Visibility.PUBLIC);
        teamSlug = teamRepository.findById(teamId).orElseThrow().getSlug();
        Long otherTeamId = saveTeam(TeamEntity.Visibility.PUBLIC);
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
        // 在籍の無い所属者（チームを離脱してロールだけ残った ADMIN / DEPUTY_ADMIN）。一覧は 403 で見える依頼が無い。
        MembershipTestHelper.insertUserRole(em, id(Actor.USER_ROLES_ONLY_ADMIN), "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, id(Actor.USER_ROLES_ONLY_DEPUTY), "DEPUTY_ADMIN", teamId, null);
        // GUEST は V298 以降、在籍と並ばない（在籍と並ぶ GUEST 行は是正済み）。在籍の無い GUEST だけが現存する形。
        MembershipTestHelper.insertUserRole(em, id(Actor.GUEST_ROLE_ONLY), "GUEST", teamId, null);
        MembershipTestHelper.insertUserRole(em, id(Actor.OTHER_ADMIN), "ADMIN", otherTeamId, null);
        MembershipTestHelper.insertUserRole(em, id(Actor.SYSTEM_ADMIN), "SYSTEM_ADMIN", null, null);
        for (Fixture fixture : Fixture.values()) {
            schedules.put(fixture, saveSchedule(teamId, fixture));
        }
        em.flush();
        em.clear();
        assertThat(swapRepository.findById(ABSENT_ID)).isEmpty();
    }

    @AfterTransaction
    void 機能フラグのキャッシュをrollback後に戻す() {
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 期待表
    // ═════════════════════════════════════════════════════════════════════

    static boolean hasAccepter(SwapRequestStatus status) {
        return status == SwapRequestStatus.ACCEPTED || status == SwapRequestStatus.APPROVED
                || status == SwapRequestStatus.REJECTED;
    }

    /**
     * 期待応答（陣立て書 改訂節の応答表。可視性による 403/404 と、業務上の操作可能状態を分けて書く）。
     *
     * @param toggle チームの閲覧切替（MANAGE_SHIFTS 無しの DEPUTY_ADMIN に閲覧を許すか）
     */
    static Expect expected(Actor actor, Fixture fixture, Shape shape, SwapRequestStatus status, Op op, boolean toggle) {
        return switch (actor) {
            case OTHER_ADMIN, OUTSIDER, SYSTEM_ADMIN, SUPPORTER, USER_ROLES_ONLY_ADMIN, USER_ROLES_ONLY_DEPUTY,
                 GUEST_ROLE_ONLY -> NOT_FOUND;
            case REQUESTER -> requesterOutcome(status, op);
            case ADMIN, DEPUTY_WITH -> managerOutcome(fixture, shape, status, op);
            case DEPUTY_WITHOUT -> toggle ? viewerOutcome(shape, status, op) : memberOutcome(fixture, shape, status, op);
            case MEMBER -> memberOutcome(fixture, shape, status, op);
        };
    }

    /** 一般メンバー（閲覧切替 OFF の権限なし DEPUTY を含む）: 一覧に出る（P かつ関係あり）なら 403、出なければ不在と同じ 404。 */
    private static Expect memberOutcome(Fixture fixture, Shape shape, SwapRequestStatus status, Op op) {
        if (fixture.hidden) {
            return NOT_FOUND;
        }
        if (op == Op.ACCEPT) {
            // 承諾は #6241 のまま。是正前の指名外受諾者（ACCEPTER_ONLY）も承諾資格が無いので 404（M1b）。
            if (!shape.acceptableByActor()) {
                return NOT_FOUND;
            }
            return status == SwapRequestStatus.PENDING ? Expect.ok(200) : INVALID_SWAP_STATUS;
        }
        return shape.relatedToActor() ? FORBIDDEN : NOT_FOUND;
    }

    /** 閲覧切替 ON の権限なし DEPUTY（全件を閲覧できる）: 管理操作は常に 403、承諾は #6241 のまま。 */
    private static Expect viewerOutcome(Shape shape, SwapRequestStatus status, Op op) {
        if (op == Op.ACCEPT) {
            if (!shape.acceptableByActor()) {
                return FORBIDDEN;
            }
            return status == SwapRequestStatus.PENDING ? Expect.ok(200) : INVALID_SWAP_STATUS;
        }
        return FORBIDDEN;
    }

    /** 管理者（ADMIN・MANAGE_SHIFTS 付き DEPUTY）: 業務上の操作可能状態どおり（従来どおり）。 */
    private static Expect managerOutcome(Fixture fixture, Shape shape, SwapRequestStatus status, Op op) {
        return switch (op) {
            case ACCEPT -> !shape.acceptableByActor() ? FORBIDDEN
                    : status == SwapRequestStatus.PENDING ? Expect.ok(200) : INVALID_SWAP_STATUS;
            // 却下も validateAcceptedStatus を通る（ACCEPTED のみ）。親の状態は問わない。
            case REJECT -> status == SwapRequestStatus.ACCEPTED ? Expect.ok(200) : INVALID_SWAP_STATUS;
            // 承認: 状態（ACCEPTED のみ）→ 受諾者の指名確認（403。業務 tx の前）→ 親の状態（PUBLISHED のみ）。
            case APPROVE -> status != SwapRequestStatus.ACCEPTED ? INVALID_SWAP_STATUS
                    : !shape.acceptableByAccepter() ? FORBIDDEN
                    : fixture != Fixture.PUBLISHED ? INVALID_SCHEDULE_STATUS : Expect.ok(200);
            case RESOLVE_UNKNOWN_ACTION -> Expect.error(400, "COMMON_001");
            case CANCEL -> status == SwapRequestStatus.PENDING ? Expect.ok(204) : INVALID_SWAP_STATUS;
        };
    }

    /** 申請者本人（M5: 従来どおり。本人の経路は親の状態を読まない）。 */
    private static Expect requesterOutcome(SwapRequestStatus status, Op op) {
        return switch (op) {
            case REJECT, APPROVE, RESOLVE_UNKNOWN_ACTION -> FORBIDDEN;
            case CANCEL -> status == SwapRequestStatus.PENDING ? Expect.ok(204) : INVALID_SWAP_STATUS;
            case ACCEPT -> status == SwapRequestStatus.PENDING ? Expect.error(400, "SHIFT_016") : INVALID_SWAP_STATUS;
        };
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1/AC-2/AC-3/AC-5: 主体 × 親 6 状態 × 関係の形 × 依頼の状態 × 操作
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"MEMBER", "DEPUTY_WITHOUT"})
    @DisplayName("AC-1/AC-3: 一般メンバー（閲覧切替 OFF の権限なし DEPUTY を含む）は、一覧に出る依頼（公開側で関係あり）だけ 403、ほかは状態に依らず不在と同一の 404。承諾は #6241 のまま")
    void 一般メンバーの応答は一覧の可視範囲どおり(Actor actor) throws Exception {
        assertMatrix(actor, false, ALL_SHAPES, ALL_STATUSES);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"SUPPORTER", "USER_ROLES_ONLY_ADMIN", "USER_ROLES_ONLY_DEPUTY",
            "GUEST_ROLE_ONLY", "OTHER_ADMIN", "OUTSIDER", "SYSTEM_ADMIN"})
    @DisplayName("AC-1/AC-9: 一覧が 403 の人（SUPPORTER・在籍の無い ADMIN/DEPUTY/GUEST）と越境・部外者・SYSTEM_ADMIN は、指名・受諾済みの依頼でも全操作が不在と同一の 404")
    void 一覧で何も見えない人は全操作が404(Actor actor) throws Exception {
        assertMatrix(actor, false, FEW_SHAPES, FEW_STATUSES);
    }

    @Test
    @DisplayName("AC-1: 閲覧切替 ON の権限なし DEPUTY は全件を閲覧できるので、承認/却下・他人の取消は未公開でも 403、承諾は #6241 のまま")
    void 閲覧切替ONの権限なし副管理者は403() throws Exception {
        setDeputyViewToggle(true);
        assertMatrix(Actor.DEPUTY_WITHOUT, true, List.of(Shape.OC, Shape.S1, Shape.NOT_S1, Shape.SN_NULL,
                Shape.ACCEPTER_ONLY), FEW_STATUSES);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"ADMIN", "DEPUTY_WITH"})
    @DisplayName("AC-1（対照）: 管理者は従来どおり業務の結果（却下は ACCEPTED のみ、承認は ACCEPTED かつ PUBLISHED のみ・指名外受諾は 403、取消は PENDING のみ、列挙値外 action は 400）")
    void 管理者は従来どおり(Actor actor) throws Exception {
        assertMatrix(actor, false, List.of(Shape.OC, Shape.NOT_S1, Shape.ACCEPTER_ONLY), ALL_STATUSES);
    }

    @Test
    @DisplayName("AC-8（M5）: 申請者本人は従来どおり（承認/却下は 403、取消は PENDING 204・他 409、承諾は PENDING 400・他 409）。親の公開状態に依存しない")
    void 申請者本人は従来どおり() throws Exception {
        assertMatrix(Actor.REQUESTER, false, List.of(Shape.OC, Shape.NOT_S1), ALL_STATUSES);
    }

    private void assertMatrix(Actor actor, boolean toggle, List<Shape> shapes, List<SwapRequestStatus> statuses)
            throws Exception {
        List<String> mismatches = new ArrayList<>();
        Map<Op, MvcResult> absent = new EnumMap<>(Op.class);
        for (Op op : Op.values()) {
            absent.put(op, perform(actor, request(op, ABSENT_ID)));
        }
        int cases = 0;
        for (Fixture fixture : Fixture.values()) {
            for (Shape shape : shapes) {
                for (SwapRequestStatus status : statuses) {
                    if (!shape.validWith(status)) {
                        continue;
                    }
                    // 拒否の操作は同じ依頼を使い回す（DB 不変を毎回確かめる）。成功が期待される操作だけ新しい依頼で叩く。
                    Long shared = swap(fixture, shape, status, id(actor));
                    for (Op op : Op.values()) {
                        Expect expect = expected(actor, fixture, shape, status, op, toggle);
                        Long swapId = expect.success() ? swap(fixture, shape, status, id(actor)) : shared;
                        String label = actor + " × " + fixture + " × " + shape + " × " + status + " × " + op
                                + " (toggle=" + toggle + ")";
                        cases++;
                        String before = fingerprint(swapId);
                        MvcResult actual = perform(actor, request(op, swapId));
                        checkOutcome(mismatches, label, expect, actual, absent.get(op));
                        if (!expect.success() && !fingerprint(swapId).equals(before)) {
                            mismatches.add(label + ": 拒否で依頼・枠・割当履歴・件数が変わった");
                        }
                    }
                }
            }
        }
        assertNoMismatch(mismatches, cases);
    }

    private void checkOutcome(List<String> mismatches, String label, Expect expect, MvcResult actual, MvcResult absent)
            throws Exception {
        int status = actual.getResponse().getStatus();
        String code = code(actual);
        if (status != expect.status() || (expect.code() != null && !expect.code().equals(code))) {
            mismatches.add(label + ": 期待 " + expect.status() + " " + expect.code() + " / 実際 " + status + " " + code);
            return;
        }
        if (expect.status() == 404) {
            // AC-2: 不在 swapId と status・本文 JSON 全体・Content-Type が一致（絶対値は上で 404・SHIFT_005 を固定済み）。
            if (absent.getResponse().getStatus() != status || !body(absent).equals(body(actual))
                    || !String.valueOf(absent.getResponse().getContentType())
                    .equals(String.valueOf(actual.getResponse().getContentType()))) {
                mismatches.add(label + ": 404 が不在 swapId の応答と一致しない（実際 " + body(actual) + " / 不在 "
                        + body(absent) + "）");
            }
        }
    }

    private static void assertNoMismatch(List<String> mismatches, int cases) {
        assertThat(mismatches)
                .as("期待表との食い違い %d 件 / %d 件（先頭 60 件）: %n%s", mismatches.size(), cases,
                        String.join("\n", mismatches.subList(0, Math.min(60, mismatches.size()))))
                .isEmpty();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-2: 入力の形式検証（Controller の @Valid）は実在に依存せず先
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"MEMBER", "SUPPORTER", "OUTSIDER", "ADMIN"})
    @DisplayName("AC-2: action の欠落・adminNote の上限超過（DTO の @NotNull/@Size）は、実在する依頼でも不在の swapId と同じ 400 で、DB を変えない")
    void 形式検証の400は実在に依らない(Actor actor) throws Exception {
        Long swapId = swap(Fixture.PUBLISHED, Shape.OC, SwapRequestStatus.ACCEPTED, id(actor));
        List<Map<String, Object>> bodies = new ArrayList<>();
        bodies.add(Map.of("adminNote", "action が無い"));
        bodies.add(Map.of("action", "REJECT", "adminNote", "x".repeat(501)));
        for (Map<String, Object> payload : bodies) {
            String before = fingerprint(swapId);
            MvcResult actual = perform(actor, resolveWith(swapId, payload));
            MvcResult absent = perform(actor, resolveWith(ABSENT_ID, payload));
            assertThat(actual.getResponse().getStatus()).as(actor + " " + payload.keySet() + ": " + body(actual))
                    .isEqualTo(400);
            assertThat(body(actual)).as(actor + " 本文 = 不在").isEqualTo(body(absent));
            assertThat(fingerprint(swapId)).as(actor + " DB 不変").isEqualTo(before);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-4: 一覧に出る集合 ＝ 403 の集合、出ない ＝ 404（管理権限の無い非申請者・操作別・status フィルタなし）
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Actor.class, names = {"MEMBER", "DEPUTY_WITHOUT"})
    @DisplayName("AC-4: 一般メンバーの一覧（status 指定なし・本人の申請を除く）に出る依頼の集合 ＝ 承認/却下・取消が 403 になる集合、出ない依頼は不在と同一の 404。承諾は出ない依頼が 404、出る依頼は是正前の指名外受諾（M1b）を除き 404 にならない")
    void 一覧に出る集合と403の集合が一致する(Actor actor) throws Exception {
        Set<Long> created = new HashSet<>();
        Set<Long> accepterOnly = new HashSet<>();
        for (Fixture fixture : Fixture.values()) {
            for (Shape shape : Shape.values()) {
                for (SwapRequestStatus status : ALL_STATUSES) {
                    if (!shape.validWith(status)) {
                        continue;
                    }
                    Long swapId = swap(fixture, shape, status, id(actor));
                    created.add(swapId);
                    if (shape == Shape.ACCEPTER_ONLY) {
                        accepterOnly.add(swapId);
                    }
                }
            }
        }
        // 本人が申請した依頼（一覧には出るが比較の対象外。申請者本人の経路は AC-8）。
        Long own = swapBy(Fixture.PUBLISHED, id(actor), "OPEN_CALL", true, null, SwapRequestStatus.PENDING, null);
        em.flush();
        em.clear();

        Set<Long> listed = new HashSet<>();
        MvcResult list = perform(actor, get(SWAPS).param("teamId", teamId.toString()));
        assertThat(list.getResponse().getStatus()).as(body(list)).isEqualTo(200);
        for (JsonNode node : objectMapper.readTree(body(list)).path("data")) {
            if (node.path("requesterId").asLong() != id(actor)) {
                listed.add(node.path("id").asLong());
            }
        }
        assertThat(listed).as("一覧にはこのテストで作った依頼だけが出る").isSubsetOf(created).doesNotContain(own);
        assertThat(listed).as("対照: 公開側の関係ありの依頼は一覧に出る").isNotEmpty();

        for (Op op : List.of(Op.REJECT, Op.APPROVE, Op.RESOLVE_UNKNOWN_ACTION, Op.CANCEL)) {
            Set<Long> forbidden = new HashSet<>();
            Set<Long> other = new HashSet<>();
            for (Long swapId : created) {
                int status = perform(actor, request(op, swapId)).getResponse().getStatus();
                if (status == 403) {
                    forbidden.add(swapId);
                } else if (status != 404) {
                    other.add(swapId);
                }
            }
            assertThat(other).as(op + ": 403/404 以外の応答（見えない人に 400・409 を返していない）").isEmpty();
            assertThat(forbidden).as(op + ": 一覧に出る依頼 ＝ 403 の依頼（出ない依頼は 404）").isEqualTo(listed);
        }
        Set<Long> acceptNotConcealed = new HashSet<>();
        for (Long swapId : created) {
            if (perform(actor, request(Op.ACCEPT, swapId)).getResponse().getStatus() != 404) {
                acceptNotConcealed.add(swapId);
            }
        }
        Set<Long> expectedAccept = new HashSet<>(listed);
        expectedAccept.removeAll(accepterOnly);
        assertThat(acceptNotConcealed).as("承諾: 一覧に出ない依頼は 404、出る依頼は是正前の指名外受諾（M1b）だけ 404")
                .isEqualTo(expectedAccept);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 非公開チームの上限・親の削除・本人の取消（AC-1 の追加行・AC-8）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-1: 非公開チーム（MEMBERS_AND_ABOVE）に在籍する上限超えの SUPPORTER は全操作が不在と同一の 404、同じチームの一般メンバーの関係ありは 403（対照）")
    void 非公開チームの上限超えは404() throws Exception {
        Long privateTeam = saveTeam(TeamEntity.Visibility.MEMBERS_AND_ABOVE);
        Long capped = newUser();
        Long member = newUser();
        Long requester = newUser();
        MembershipTestHelper.insertMembership(em, capped, ScopeType.TEAM, privateTeam, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, privateTeam, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, requester, ScopeType.TEAM, privateTeam, RoleKind.MEMBER);
        Long scheduleId = saveSchedule(privateTeam, Fixture.PUBLISHED);
        List<String> mismatches = new ArrayList<>();
        for (SwapRequestStatus status : FEW_STATUSES) {
            Long swapId = swapOn(scheduleId, requester, "OPEN_CALL", true, null, status,
                    hasAccepter(status) ? member : null);
            for (Op op : Op.values()) {
                String before = fingerprint(swapId);
                checkOutcome(mismatches, "非公開チームの上限超え × " + status + " × " + op, NOT_FOUND,
                        performAs(capped, request(op, swapId)), performAs(capped, request(op, ABSENT_ID)));
                if (!fingerprint(swapId).equals(before)) {
                    mismatches.add(status + " × " + op + ": 拒否で DB が変わった");
                }
                if (op != Op.ACCEPT) {
                    checkOutcome(mismatches, "非公開チームの一般メンバー（関係あり） × " + status + " × " + op, FORBIDDEN,
                            performAs(member, request(op, swapId)), null);
                }
            }
        }
        assertNoMismatch(mismatches, FEW_STATUSES.size() * Op.values().length * 2);
    }

    @Test
    @DisplayName("AC-1/AC-8: 親（シフト表）が論理削除された依頼は、関係ありの一般メンバー・管理者にも全操作で不在と同一の 404。申請者本人の PENDING 取消だけは従来どおり 204")
    void 親が削除された依頼は404で本人取消だけ204() throws Exception {
        Long scheduleId = saveSchedule(teamId, Fixture.PUBLISHED);
        Long accepted = swapOn(scheduleId, id(Actor.REQUESTER), "OPEN_CALL", true, null, SwapRequestStatus.ACCEPTED,
                bystander2);
        Long pending = swapOn(scheduleId, id(Actor.REQUESTER), "OPEN_CALL", true, null, SwapRequestStatus.PENDING, null);
        em.flush();
        em.createNativeQuery("UPDATE shift_schedules SET deleted_at = NOW() WHERE id = :id")
                .setParameter("id", scheduleId).executeUpdate();
        em.clear();
        List<String> mismatches = new ArrayList<>();
        for (Actor actor : List.of(Actor.MEMBER, Actor.ADMIN, Actor.SUPPORTER, Actor.USER_ROLES_ONLY_ADMIN)) {
            for (Op op : Op.values()) {
                Long swapId = op == Op.CANCEL || op == Op.ACCEPT ? pending : accepted;
                String before = fingerprint(swapId);
                checkOutcome(mismatches, "親削除 × " + actor + " × " + op, NOT_FOUND,
                        perform(actor, request(op, swapId)), perform(actor, request(op, ABSENT_ID)));
                if (!fingerprint(swapId).equals(before)) {
                    mismatches.add(actor + " × " + op + ": 拒否で DB が変わった");
                }
            }
        }
        assertNoMismatch(mismatches, 4 * Op.values().length);
        MvcResult own = perform(Actor.REQUESTER, request(Op.CANCEL, pending));
        assertThat(own.getResponse().getStatus()).as("本人の PENDING 取消は親の存在に依存しない: " + body(own))
                .isEqualTo(204);
        em.flush();
        em.clear();
        assertThat(swapRepository.findById(pending).orElseThrow().getStatus()).isEqualTo(SwapRequestStatus.CANCELLED);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /** 申請者 REQUESTER の依頼。宛先・受諾者は {@code shape} を {@code actorId} から見た形にする。 */
    private Long swap(Fixture fixture, Shape shape, SwapRequestStatus status, Long actorId) {
        String targets = switch (shape) {
            case OC, OC_LEGACY_FLAG_ONLY, OC_MODE_ONLY -> null;
            case S1 -> "[" + actorId + "]";
            case S2 -> "[" + actorId + "," + bystander1 + "]";
            case NOT_S1, ACCEPTER_ONLY -> "[" + bystander1 + "]";
            case SN_NULL -> null;
            case SN_EMPTY -> "[]";
            case SN_BROKEN -> "{\"broken\": [" + actorId + "]}";
            case UNKNOWN_MODE -> "[" + actorId + "]";
        };
        Long accepter = !hasAccepter(status) ? null : shape == Shape.ACCEPTER_ONLY ? actorId : bystander2;
        return swapBy(fixture, id(Actor.REQUESTER), shape.mode, shape.flag, targets, status, accepter);
    }

    private Long swapBy(Fixture fixture, Long requesterId, String mode, boolean flag, String targets,
                        SwapRequestStatus status, Long accepterId) {
        return swapOn(schedules.get(fixture), requesterId, mode, flag, targets, status, accepterId);
    }

    private Long swapOn(Long scheduleId, Long requesterId, String mode, boolean flag, String targets,
                        SwapRequestStatus status, Long accepterId) {
        slotSeq++;
        // 枠は依頼ごとに別日にする（承認で担当が移っても同じシフト表の他の枠と時間が重ならない）。
        Long slotId = slotRepository.save(ShiftSlotEntity.builder().scheduleId(scheduleId)
                .slotDate(LocalDate.of(2030, 1, 1).plusDays(slotSeq % 360))
                .startTime(LocalTime.of(9, 0)).endTime(LocalTime.of(18, 0))
                .requiredCount(2).assignedUserIds("[" + requesterId + "]").build()).getId();
        Long id = swapRepository.save(ShiftSwapRequestEntity.builder()
                .slotId(slotId).requesterId(requesterId).accepterId(accepterId).status(status)
                .reason("実在秘匿の試練").isOpenCall(flag).recipientMode(mode)
                .targetUserIds(targets).build()).getId();
        em.flush();
        return id;
    }

    private MockHttpServletRequestBuilder request(Op op, Long swapId) throws Exception {
        return switch (op) {
            case REJECT -> resolveWith(swapId, Map.of("action", "REJECT", "adminNote", "試練"));
            case APPROVE -> resolveWith(swapId, Map.of("action", "APPROVE", "adminNote", "試練"));
            case RESOLVE_UNKNOWN_ACTION -> resolveWith(swapId, Map.of("action", "approve", "adminNote", "試練"));
            case CANCEL -> delete(SWAPS + "/{id}", swapId);
            case ACCEPT -> post(SWAPS + "/{id}/accept", swapId);
        };
    }

    private MockHttpServletRequestBuilder resolveWith(Long swapId, Map<String, Object> payload) throws Exception {
        return post(SWAPS + "/{id}/resolve", swapId).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(payload));
    }

    /**
     * AC-5: 拒否で変わってはならない行（当該依頼・その枠・枠の割当履歴の全列）と、交代依頼の総件数。
     */
    private String fingerprint(Long swapId) {
        em.flush();
        em.clear();
        Map<String, String> result = new LinkedHashMap<>();
        result.put("swap", rows("SELECT * FROM shift_swap_requests WHERE id = :id", swapId));
        result.put("slot", rows("SELECT * FROM shift_slots WHERE id = (SELECT slot_id FROM shift_swap_requests "
                + "WHERE id = :id)", swapId));
        result.put("assignments", rows("SELECT * FROM shift_assignments WHERE slot_id = (SELECT slot_id FROM "
                + "shift_swap_requests WHERE id = :id) ORDER BY id", swapId));
        result.put("total", String.valueOf(swapRepository.count()));
        return result.toString();
    }

    private String rows(String sql, Long param) {
        @SuppressWarnings("unchecked")
        List<Object> rows = em.createNativeQuery(sql).setParameter("id", param).getResultList();
        return rows.stream().map(r -> r instanceof Object[] cols ? Arrays.deepToString(cols) : String.valueOf(r))
                .toList().toString();
    }

    private void setDeputyViewToggle(boolean enabled) throws Exception {
        MvcResult result = perform(Actor.ADMIN, patch("/api/v1/teams/{slug}/shift-settings", teamSlug)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("deputyShiftViewEnabled", enabled))));
        assertThat(result.getResponse().getStatus()).as("閲覧切替の設定（前提）: " + body(result)).isEqualTo(200);
    }

    private Long saveSchedule(Long scheduleTeamId, Fixture fixture) {
        Long id = scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(scheduleTeamId).title("実在秘匿の試練 " + fixture)
                .periodType(ShiftPeriodType.MONTHLY)
                .startDate(LocalDate.of(2030, 1, 1)).endDate(LocalDate.of(2030, 12, 31))
                .status(fixture.status)
                .publishedAt(fixture.published ? LocalDateTime.of(2029, 12, 20, 9, 0) : null)
                .createdBy(id(Actor.ADMIN)).build()).getId();
        em.flush();
        return id;
    }

    private Long newUser() {
        long id = UUID.randomUUID().getMostSignificantBits() & Long.MAX_VALUE;
        MembershipTestHelper.insertActiveUser(em, id);
        return id;
    }

    private Long saveTeam(TeamEntity.Visibility visibility) {
        return teamRepository.saveAndFlush(TeamEntity.builder()
                .name("交代実在秘匿チーム").slug("swcrc-" + UUID.randomUUID().toString().substring(0, 20))
                .template("sports").visibility(visibility).supporterEnabled(true).build()).getId();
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

    private final Map<Long, String> bearers = new HashMap<>();

    private String bearer(Long id) {
        return bearers.computeIfAbsent(id, key -> "Bearer " + authTokenService.issueAccessToken(key,
                roleClaimResolver.resolveRoles(key), statusClaimResolver.isPendingParentalConsent(key)));
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String code(MvcResult result) throws Exception {
        String content = body(result);
        if (content.isBlank()) {
            return null;
        }
        JsonNode error = objectMapper.readTree(content).get("error");
        return error == null || error.get("code") == null ? null : error.get("code").asText();
    }
}
