package com.mannschaft.app.recruitment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.recruitment.entity.RecruitmentCategoryEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentListingEntity;
import com.mannschaft.app.recruitment.repository.RecruitmentCategoryRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentListingRepository;
import com.mannschaft.app.recruitment.service.RecruitmentManageAccessGate;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261217-1435 下書き（DRAFT）募集の閲覧範囲の契約テスト（試練）。
 *
 * <p>マスター御裁可: 下書きを見られるのは「募集を管理できる人」（{@link RecruitmentManageAccessGate#canManage} が真の人:
 * 在籍中 ADMIN、MANAGE_RECRUITMENTS を持つ在籍中 DEPUTY_ADMIN）と「在籍中の作成者本人」（権限を失っていても、在籍中なら
 * 自分の下書きは見るだけ可）だけ。見られない人には、詳細・申込・キャンセル料の試算のどれも、存在しない ID と同じ
 * 404 R001 を返す（メンバーへの 403 R020・申込の 409 で存在を知らせない）。SYSTEM_ADMIN も素通しなし。
 * チーム・組織の一覧には見られない下書きを出さず、totalElements にも数えない（作成者本人の下書きは含める）。</p>
 *
 * <h2>主体 × 経路の応答表（チーム・組織で同じ）</h2>
 * <pre>
 * 主体                                       | 一覧（下書き）          | 詳細・試算        | 申込
 * A（ADMIN）・Dp（権限ありの DEPUTY）         | 全下書き                | 200               | 409 R103（下書き）
 * MC（作成者の MEMBER）・C（権限を失った作成者） | 自分の下書きだけ        | 自分 200／他 404  | 自分 409 R103／他 404
 * Dn（権限なし DEPUTY）・M（他人の MEMBER）・S  | 出ない                  | 404 R001          | 404 R001
 * F（在籍を失った作成者）・X（他スコープ ADMIN）・O（部外者）・SA | 一覧 403 C002（是正前どおり） | 404 R001 | 404 R001
 * </pre>
 * <p>書き込み・管理系（編集・公開・取り下げ・アーカイブ・配信対象・参加者一覧）も、下書きを見られない人には 404 R001、
 * 見られるが書けない人（在籍中の作成者で権限なし）には 403 COMMON_002（御裁可）。サポーターに変わった作成者も在籍中なら
 * 自分の下書きを見るだけでき、非公開チームで親チームの上限を越える作成者は見られない。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261217-1435 下書き募集の閲覧範囲 契約テスト")
class RecruitmentDraftVisibilityContractIT extends AbstractMySqlIntegrationTest {

    private static final String C002 = CommonErrorCode.COMMON_002.getCode();
    private static final String R001 = RecruitmentErrorCode.LISTING_NOT_FOUND.getCode();
    private static final String R103 = RecruitmentErrorCode.DRAFT_NOT_APPLICABLE.getCode();
    private static final long MISSING_ID = 999_999_999L;

    /** 下書きの詳細系の経路。 */
    enum DraftEp {
        DETAIL, ESTIMATE, APPLY
    }

    /** 下書きへの書き込み・管理系の経路（申込確定は RecruitmentManagePermissionContractIT が固定）。 */
    enum ManageEp {
        UPDATE, PUBLISH, CANCEL, ARCHIVE, DIST_GET, DIST_PUT, PARTICIPANTS
    }

    /** スコープの種類。 */
    enum Kind {
        TEAM, ORGANIZATION
    }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private RecruitmentCategoryRepository categoryRepository;
    @Autowired
    private RecruitmentListingRepository listingRepository;

    /** 外部境界（Stripe）のみ差し替える（他の recruitment 契約 IT と同じ構成でコンテキストを共有する）。 */
    @MockitoBean
    private com.mannschaft.app.payment.stripe.StripePaymentProvider stripePaymentProvider;

    @PersistenceContext
    private EntityManager em;

    private Long categoryId;
    private Long systemAdminId;
    private Long outsiderId;
    private final Map<Kind, Fx> fx = new LinkedHashMap<>();

    /** 1 スコープ分のフィクスチャ。 */
    private record Fx(Kind kind, Long scopeId, Long admin, Long deputyGranted, Long deputyUngranted,
                      Long memberCreator, Long memberOther, Long supporter, Long creatorLost, Long formerCreator,
                      Long otherAdmin, Long draftByAdmin, Long draftByMember, Long draftByLost, Long draftByFormer,
                      Long openListing) {

        String path() {
            return kind == Kind.TEAM ? "teams" : "organizations";
        }

        List<Long> drafts() {
            return List.of(draftByAdmin, draftByMember, draftByLost, draftByFormer);
        }

        List<Long> managers() {
            return List.of(admin, deputyGranted);
        }

        /** 在籍していて管理できず、自分の下書きも無い人。 */
        List<Long> insidersWithoutDraft() {
            return List.of(deputyUngranted, memberOther, supporter);
        }

        /** 在籍していない人（一覧そのものが 403）。 */
        List<Long> outsiders(Long outsider, Long systemAdmin) {
            return List.of(formerCreator, otherAdmin, outsider, systemAdmin);
        }

        /** 作成者本人の下書き（在籍中の作成者だけ）。 */
        Map<Long, Long> ownDraftOf() {
            return Map.of(memberCreator, draftByMember, creatorLost, draftByLost);
        }
    }

    @BeforeEach
    void setUp() {
        fx.clear();
        categoryId = categoryRepository.save(RecruitmentCategoryEntity.builder()
                .code("DRVIS_TEST")
                .nameI18nKey("recruitment.category.drvisTest")
                .defaultParticipationType(RecruitmentParticipationType.INDIVIDUAL)
                .displayOrder(0)
                .isActive(true)
                .build()).getId();
        systemAdminId = insertUser("drvis-sysadmin@example.com");
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
        outsiderId = insertUser("drvis-outsider@example.com");
        for (Kind kind : Kind.values()) {
            fx.put(kind, build(kind));
        }
        em.flush();
        em.clear();
    }

    private Fx build(Kind kind) {
        String p = kind == Kind.TEAM ? "t" : "o";
        Long scopeId = kind == Kind.TEAM ? insertTeam("DRVIS チーム") : insertOrganization("DRVIS 組織");
        Long otherScopeId = kind == Kind.TEAM ? insertTeam("DRVIS 他チーム") : insertOrganization("DRVIS 他組織");
        ScopeType scopeType = kind == Kind.TEAM ? ScopeType.TEAM : ScopeType.ORGANIZATION;

        Long admin = insertUser("drvis-" + p + "-admin@example.com");
        Long deputyGranted = insertUser("drvis-" + p + "-dp@example.com");
        Long deputyUngranted = insertUser("drvis-" + p + "-dn@example.com");
        Long memberCreator = insertUser("drvis-" + p + "-mc@example.com");
        Long memberOther = insertUser("drvis-" + p + "-m@example.com");
        Long supporter = insertUser("drvis-" + p + "-s@example.com");
        Long creatorLost = insertUser("drvis-" + p + "-c@example.com");
        Long formerCreator = insertUser("drvis-" + p + "-f@example.com");
        Long otherAdmin = insertUser("drvis-" + p + "-x@example.com");

        member(admin, scopeType, scopeId, "ADMIN");
        member(deputyGranted, scopeType, scopeId, "DEPUTY_ADMIN");
        member(deputyUngranted, scopeType, scopeId, "DEPUTY_ADMIN");
        MembershipTestHelper.insertMembership(em, memberCreator, scopeType, scopeId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, memberOther, scopeType, scopeId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, supporter, scopeType, scopeId, RoleKind.SUPPORTER);
        // C: 権限ありの DEPUTY として下書きを作ったあと、権限グループから外れた人（= 権限なしの在籍 DEPUTY）
        member(creatorLost, scopeType, scopeId, "DEPUTY_ADMIN");
        // F: 下書きを作ったあと、在籍（memberships）を失った人（ロールも無い）
        member(otherAdmin, scopeType, otherScopeId, "ADMIN");
        if (kind == Kind.TEAM) {
            MembershipTestHelper.grantTeamDeputyPermission(em, deputyGranted, scopeId,
                    RecruitmentManageAccessGate.MANAGE_RECRUITMENTS);
        } else {
            MembershipTestHelper.grantOrganizationDeputyPermission(em, deputyGranted, scopeId,
                    RecruitmentManageAccessGate.MANAGE_RECRUITMENTS);
        }

        RecruitmentScopeType rst = kind == Kind.TEAM ? RecruitmentScopeType.TEAM : RecruitmentScopeType.ORGANIZATION;
        LocalDateTime base = LocalDateTime.now().plusDays(30).withNano(0);
        Long draftByAdmin = insertListing(rst, scopeId, RecruitmentListingStatus.DRAFT, admin, base.plusDays(1));
        Long draftByMember = insertListing(rst, scopeId, RecruitmentListingStatus.DRAFT, memberCreator,
                base.plusDays(2));
        Long draftByLost = insertListing(rst, scopeId, RecruitmentListingStatus.DRAFT, creatorLost, base.plusDays(3));
        Long draftByFormer = insertListing(rst, scopeId, RecruitmentListingStatus.DRAFT, formerCreator,
                base.plusDays(4));
        Long openListing = insertListing(rst, scopeId, RecruitmentListingStatus.OPEN, admin, base);
        return new Fx(kind, scopeId, admin, deputyGranted, deputyUngranted, memberCreator, memberOther, supporter,
                creatorLost, formerCreator, otherAdmin, draftByAdmin, draftByMember, draftByLost, draftByFormer,
                openListing);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 一覧（チーム・組織）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("一覧: 見られない下書きを出さず、totalElements にも数えない")
    class ListByScope {

        @Test
        @DisplayName("ADMIN・権限ありの DEPUTY は全下書きと公開中を見る（件数 5）")
        void 管理者は全下書きを見る() throws Exception {
            for (Fx f : fx.values()) {
                for (Long actor : f.managers()) {
                    Page page = list(f, actor, null, 0, 50);
                    Set<Long> expected = new LinkedHashSet<>(f.drafts());
                    expected.add(f.openListing());
                    assertThat(page.ids()).as("%s actor=%d", f.kind(), actor).containsExactlyInAnyOrderElementsOf(expected);
                    assertThat(page.total()).as("%s actor=%d total", f.kind(), actor).isEqualTo(5);
                }
            }
        }

        @Test
        @DisplayName("作成者の MEMBER・権限を失った作成者は、自分の下書きと公開中だけを見る（件数 2）")
        void 作成者は自分の下書きだけを見る() throws Exception {
            for (Fx f : fx.values()) {
                for (Map.Entry<Long, Long> own : f.ownDraftOf().entrySet()) {
                    Page page = list(f, own.getKey(), null, 0, 50);
                    assertThat(page.ids()).as("%s actor=%d", f.kind(), own.getKey())
                            .containsExactlyInAnyOrder(own.getValue(), f.openListing());
                    assertThat(page.total()).as("%s actor=%d total", f.kind(), own.getKey()).isEqualTo(2);
                }
            }
        }

        @Test
        @DisplayName("権限なしの DEPUTY・他人の MEMBER・SUPPORTER は下書きを 1 件も見ない（件数 1）")
        void 在籍者で権限なしは下書きを見ない() throws Exception {
            for (Fx f : fx.values()) {
                for (Long actor : f.insidersWithoutDraft()) {
                    Page page = list(f, actor, null, 0, 50);
                    assertThat(page.ids()).as("%s actor=%d", f.kind(), actor).containsExactly(f.openListing());
                    assertThat(page.total()).as("%s actor=%d total", f.kind(), actor).isEqualTo(1);
                }
            }
        }

        @Test
        @DisplayName("status=DRAFT の絞り込みでも同じ範囲（管理者 4・作成者 1・他の在籍者 0）")
        void 状態の絞り込みでも同じ範囲() throws Exception {
            for (Fx f : fx.values()) {
                for (Long actor : f.managers()) {
                    Page page = list(f, actor, "DRAFT", 0, 50);
                    assertThat(page.ids()).as("%s actor=%d", f.kind(), actor)
                            .containsExactlyInAnyOrderElementsOf(f.drafts());
                    assertThat(page.total()).isEqualTo(4);
                }
                for (Map.Entry<Long, Long> own : f.ownDraftOf().entrySet()) {
                    Page page = list(f, own.getKey(), "DRAFT", 0, 50);
                    assertThat(page.ids()).as("%s actor=%d", f.kind(), own.getKey()).containsExactly(own.getValue());
                    assertThat(page.total()).isEqualTo(1);
                }
                for (Long actor : f.insidersWithoutDraft()) {
                    Page page = list(f, actor, "DRAFT", 0, 50);
                    assertThat(page.ids()).as("%s actor=%d", f.kind(), actor).isEmpty();
                    assertThat(page.total()).as("%s actor=%d total", f.kind(), actor).isZero();
                }
            }
        }

        @Test
        @DisplayName("ページングの件数・ページ数も見える範囲で数える（作成者 size=1 で total 2・2 ページ、重複・欠落なし）")
        void ページングは見える範囲で数える() throws Exception {
            for (Fx f : fx.values()) {
                Page first = list(f, f.memberCreator(), null, 0, 1);
                Page second = list(f, f.memberCreator(), null, 1, 1);
                assertThat(first.total()).isEqualTo(2);
                assertThat(first.totalPages()).isEqualTo(2);
                List<Long> all = new ArrayList<>(first.ids());
                all.addAll(second.ids());
                assertThat(all).containsExactlyInAnyOrder(f.draftByMember(), f.openListing());
            }
        }

        @Test
        @DisplayName("開始日時が同じ募集はページ間で重複・欠落しない（ORDER BY startAt DESC, id DESC）")
        void 同じ開始日時のページングは安定する() throws Exception {
            Fx f = fx.get(Kind.TEAM);
            LocalDateTime same = LocalDateTime.now().plusDays(90).withNano(0);
            List<Long> ties = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                ties.add(insertListing(RecruitmentScopeType.TEAM, f.scopeId(), RecruitmentListingStatus.OPEN,
                        f.admin(), same));
            }
            em.flush();
            em.clear();
            List<Long> seen = new ArrayList<>();
            for (int page = 0; page < 6; page++) {
                seen.addAll(list(f, f.memberOther(), null, page, 1).ids());
            }
            // 開始日時の降順なので、同時刻の 6 件が先頭に id の降順で並ぶ
            List<Long> expected = new ArrayList<>(ties);
            expected.sort((a, b) -> Long.compare(b, a));
            assertThat(seen).isEqualTo(expected);
        }

        @Test
        @DisplayName("在籍を失った作成者・他スコープ ADMIN・部外者・非所属 SYSTEM_ADMIN は一覧そのものが 403 COMMON_002（是正前どおり）")
        void 部外者は一覧が403() throws Exception {
            for (Fx f : fx.values()) {
                for (Long actor : f.outsiders(outsiderId, systemAdminId)) {
                    setAuth(actor);
                    expectError(get("/api/v1/" + f.path() + "/{id}/recruitment-listings", f.scopeId()), 403, C002,
                            f.kind() + " list actor=" + actor);
                }
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 詳細・キャンセル料の試算・申込
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("詳細・試算・申込: 見られない人には存在しない ID と同じ 404 R001")
    class DraftDetail {

        @ParameterizedTest(name = "{0}")
        @EnumSource(DraftEp.class)
        @DisplayName("ADMIN・権限ありの DEPUTY は全下書きを見られる（詳細・試算 200、申込は状態の判定 409 R103）")
        void 管理者は見られる(DraftEp ep) throws Exception {
            for (Fx f : fx.values()) {
                for (Long actor : f.managers()) {
                    for (Long draft : f.drafts()) {
                        expectViewer(ep, draft, actor, f.kind() + " " + ep + " actor=" + actor + " draft=" + draft);
                    }
                }
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(DraftEp.class)
        @DisplayName("在籍中の作成者（MEMBER・権限を失った DEPUTY）は自分の下書きだけ見られ、他人の下書きは 404 R001")
        void 作成者は自分の下書きだけ(DraftEp ep) throws Exception {
            for (Fx f : fx.values()) {
                for (Map.Entry<Long, Long> own : f.ownDraftOf().entrySet()) {
                    Long actor = own.getKey();
                    for (Long draft : f.drafts()) {
                        String label = f.kind() + " " + ep + " actor=" + actor + " draft=" + draft;
                        if (draft.equals(own.getValue())) {
                            expectViewer(ep, draft, actor, label);
                        } else {
                            expectSameAsMissing(ep, draft, actor, label);
                        }
                    }
                }
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(DraftEp.class)
        @DisplayName("権限なしの DEPUTY・他人の MEMBER・SUPPORTER は全下書きで不在と同じ 404 R001（403 R020・409 で存在を知らせない）")
        void 在籍者で権限なしは不在と同じ(DraftEp ep) throws Exception {
            for (Fx f : fx.values()) {
                for (Long actor : f.insidersWithoutDraft()) {
                    for (Long draft : f.drafts()) {
                        expectSameAsMissing(ep, draft, actor,
                                f.kind() + " " + ep + " actor=" + actor + " draft=" + draft);
                    }
                }
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(DraftEp.class)
        @DisplayName("在籍を失った作成者（自分の下書きでも）・他スコープ ADMIN・部外者・非所属 SYSTEM_ADMIN は不在と同じ 404 R001")
        void 部外者は不在と同じ(DraftEp ep) throws Exception {
            for (Fx f : fx.values()) {
                for (Long actor : f.outsiders(outsiderId, systemAdminId)) {
                    for (Long draft : f.drafts()) {
                        expectSameAsMissing(ep, draft, actor,
                                f.kind() + " " + ep + " actor=" + actor + " draft=" + draft);
                    }
                }
            }
        }

        @Test
        @DisplayName("拒否された申込では DB が変わらない（参加者・参加履歴が増えない）")
        void 拒否の申込でDB不変() throws Exception {
            for (Fx f : fx.values()) {
                for (Long draft : f.drafts()) {
                    String before = footprint(draft);
                    List<Long> actors = new ArrayList<>(f.insidersWithoutDraft());
                    actors.addAll(f.outsiders(outsiderId, systemAdminId));
                    actors.addAll(f.managers());
                    for (Long actor : actors) {
                        setAuth(actor);
                        perform(request(DraftEp.APPLY, draft));
                    }
                    assertThat(footprint(draft)).as("%s draft=%d", f.kind(), draft).isEqualTo(before);
                }
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 下書きへの書き込み・管理系（御裁可: 見られない人には「見つからない」に揃える）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("書き込み・管理系: 下書きを見られない人には 404 R001、見られるが書けない人には 403 COMMON_002")
    class DraftManage {

        @ParameterizedTest(name = "{0}")
        @EnumSource(ManageEp.class)
        @DisplayName("権限なし DEPUTY・他人の MEMBER・SUPPORTER・在籍を失った作成者・他スコープ ADMIN・部外者・非所属 SYSTEM_ADMIN は全下書きで不在と同じ 404 R001。DB は変わらない")
        void 見られない人は不在と同じ(ManageEp ep) throws Exception {
            for (Fx f : fx.values()) {
                List<Long> actors = new ArrayList<>(f.insidersWithoutDraft());
                actors.addAll(f.outsiders(outsiderId, systemAdminId));
                for (Long draft : f.drafts()) {
                    String before = footprint(draft);
                    for (Long actor : actors) {
                        setAuth(actor);
                        ErrorView actual = perform(manage(ep, draft));
                        ErrorView missing = perform(manage(ep, MISSING_ID));
                        String label = f.kind() + " " + ep + " actor=" + actor + " draft=" + draft;
                        assertThat(actual.status()).as(label + " " + actual).isEqualTo(404);
                        assertThat(actual.code()).as(label + " " + actual).isEqualTo(R001);
                        assertThat(actual).as(label + " 不在と同一").isEqualTo(missing);
                    }
                    assertThat(footprint(draft)).as("%s %s draft=%d DB 不変", f.kind(), ep, draft).isEqualTo(before);
                }
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(ManageEp.class)
        @DisplayName("在籍中の作成者で管理の権限が無い人（MEMBER・権限を失った DEPUTY）は、自分の下書きに 403 COMMON_002（見えているので隠さない）、他人の下書きに 404 R001")
        void 見られるが書けない作成者は403(ManageEp ep) throws Exception {
            for (Fx f : fx.values()) {
                for (Map.Entry<Long, Long> own : f.ownDraftOf().entrySet()) {
                    setAuth(own.getKey());
                    for (Long draft : f.drafts()) {
                        String label = f.kind() + " " + ep + " actor=" + own.getKey() + " draft=" + draft;
                        if (draft.equals(own.getValue())) {
                            expectError(manage(ep, draft), 403, C002, label);
                        } else {
                            expectError(manage(ep, draft), 404, R001, label);
                        }
                    }
                }
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 作成者の在籍の境界（御裁可）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("作成者の在籍の境界")
    class CreatorMembership {

        @Test
        @DisplayName("サポーターに変わった作成者は、在籍中なら自分の下書きを見るだけできる（詳細 200・一覧に含まれる・編集は 403 COMMON_002）")
        void サポーターに変わった作成者は見るだけ() throws Exception {
            for (Fx f : fx.values()) {
                ScopeType scopeType = f.kind() == Kind.TEAM ? ScopeType.TEAM : ScopeType.ORGANIZATION;
                RecruitmentScopeType rst = f.kind() == Kind.TEAM
                        ? RecruitmentScopeType.TEAM : RecruitmentScopeType.ORGANIZATION;
                Long creator = insertUser("drvis-" + f.kind() + "-sc@example.com");
                MembershipTestHelper.insertMembership(em, creator, scopeType, f.scopeId(), RoleKind.SUPPORTER);
                Long draft = insertListing(rst, f.scopeId(), RecruitmentListingStatus.DRAFT, creator,
                        LocalDateTime.now().plusDays(60).withNano(0));
                em.flush();
                em.clear();

                setAuth(creator);
                assertThat(perform(request(DraftEp.DETAIL, draft)).status()).as("%s 詳細", f.kind()).isEqualTo(200);
                assertThat(list(f, creator, null, 0, 50).ids()).as("%s 一覧", f.kind())
                        .containsExactlyInAnyOrder(draft, f.openListing());
                setAuth(creator);
                expectError(manage(ManageEp.UPDATE, draft), 403, C002, f.kind() + " 編集");
            }
        }

        @Test
        @DisplayName("非公開チーム（MEMBERS_AND_ABOVE）で親チームの上限を越える作成者（サポーター）は自分の下書きでも見られない（詳細・申込・編集 404 R001、一覧は 403 COMMON_002）")
        void 上限を越える作成者は見られない() throws Exception {
            Long teamId = insertTeam("DRVIS 非公開チーム", "MEMBERS_AND_ABOVE");
            Long creator = insertUser("drvis-cap-sc@example.com");
            MembershipTestHelper.insertMembership(em, creator, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
            Long draft = insertListing(RecruitmentScopeType.TEAM, teamId, RecruitmentListingStatus.DRAFT, creator,
                    LocalDateTime.now().plusDays(60).withNano(0));
            em.flush();
            em.clear();

            for (DraftEp ep : DraftEp.values()) {
                expectSameAsMissing(ep, draft, creator, "上限越え " + ep);
            }
            setAuth(creator);
            expectError(manage(ManageEp.UPDATE, draft), 404, R001, "上限越え 編集");
            expectError(get("/api/v1/teams/{id}/recruitment-listings", teamId), 403, C002, "上限越え 一覧");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 判定ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /** 見られる人の応答: 詳細・試算は 200、申込は下書きの状態判定 409 R103。 */
    private void expectViewer(DraftEp ep, Long draft, Long actor, String label) throws Exception {
        setAuth(actor);
        ErrorView view = perform(request(ep, draft));
        if (ep == DraftEp.APPLY) {
            assertThat(view.status()).as(label + " " + view).isEqualTo(409);
            assertThat(view.code()).as(label + " " + view).isEqualTo(R103);
        } else {
            assertThat(view.status()).as(label + " " + view).isEqualTo(200);
        }
    }

    /** 見られない人の応答: 存在しない ID と status・code・message まで一致する 404 R001。 */
    private void expectSameAsMissing(DraftEp ep, Long draft, Long actor, String label) throws Exception {
        setAuth(actor);
        ErrorView actual = perform(request(ep, draft));
        ErrorView missing = perform(request(ep, MISSING_ID));
        assertThat(actual.status()).as(label + " " + actual).isEqualTo(404);
        assertThat(actual.code()).as(label + " " + actual).isEqualTo(R001);
        assertThat(actual).as(label + " 不在と同一").isEqualTo(missing);
    }

    private RequestBuilder request(DraftEp ep, Long listingId) {
        return switch (ep) {
            case DETAIL -> get("/api/v1/recruitment-listings/{id}", listingId);
            case ESTIMATE -> get("/api/v1/recruitment-listings/{id}/cancellation-fee-estimate", listingId);
            case APPLY -> post("/api/v1/recruitment-listings/{id}/applications", listingId)
                    .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("participantType", "USER")));
        };
    }

    private RequestBuilder manage(ManageEp ep, Long listingId) {
        String base = "/api/v1/recruitment-listings/" + listingId;
        return switch (ep) {
            case UPDATE -> patch(base).contentType(MediaType.APPLICATION_JSON).content(json(Map.of("title", "DRVIS 編集")));
            case PUBLISH -> post(base + "/publish");
            case CANCEL -> post(base + "/cancel").contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("reason", "DRVIS 中止")));
            case ARCHIVE -> post(base + "/archive");
            case DIST_GET -> get(base + "/distribution-targets");
            case DIST_PUT -> put(base + "/distribution-targets").contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("targetTypes", List.of(RecruitmentDistributionTargetType.MEMBERS.name()))));
            case PARTICIPANTS -> get(base + "/participants");
        };
    }

    /** 一覧のページ（id・totalElements・totalPages）。 */
    private record Page(List<Long> ids, long total, int totalPages) {
    }

    private Page list(Fx f, Long actor, String status, int page, int size) throws Exception {
        setAuth(actor);
        var request = get("/api/v1/" + f.path() + "/{id}/recruitment-listings", f.scopeId())
                .param("page", String.valueOf(page)).param("size", String.valueOf(size));
        if (status != null) {
            request.param("status", status);
        }
        MvcResult result = mockMvc.perform(request).andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("%s list actor=%d %s", f.kind(), actor, body).isEqualTo(200);
        JsonNode root = objectMapper.readTree(body);
        List<Long> ids = new ArrayList<>();
        root.path("data").forEach(n -> ids.add(n.path("id").asLong()));
        return new Page(ids, root.path("meta").path("total").asLong(), root.path("meta").path("totalPages").asInt());
    }

    private String json(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private void expectError(RequestBuilder request, int expectedStatus, String expectedCode, String label)
            throws Exception {
        ErrorView view = perform(request);
        assertThat(view.status()).as(label + " " + view).isEqualTo(expectedStatus);
        assertThat(view.code()).as(label + " " + view).isEqualTo(expectedCode);
    }

    private ErrorView perform(RequestBuilder request) throws Exception {
        MvcResult result = mockMvc.perform(request).andReturn();
        String body = result.getResponse().getContentAsString();
        JsonNode error = body.isBlank() ? null : objectMapper.readTree(body).path("error");
        return new ErrorView(result.getResponse().getStatus(),
                error == null ? null : error.path("code").asText(null),
                error == null ? null : error.path("message").asText(null));
    }

    private record ErrorView(int status, String code, String message) {
    }

    /** 札とその配下（参加者・参加履歴）を全列そのまま文字列にする。 */
    private String footprint(Long listingId) {
        return String.join("\n",
                rows("SELECT * FROM recruitment_listings WHERE id = " + listingId),
                rows("SELECT * FROM recruitment_participants WHERE listing_id = " + listingId + " ORDER BY id"),
                rows("SELECT * FROM recruitment_participant_history WHERE listing_id = " + listingId + " ORDER BY id"));
    }

    private String rows(String sql) {
        em.flush();
        em.clear();
        @SuppressWarnings("unchecked")
        List<Object> rows = em.createNativeQuery(sql).getResultList();
        return rows.stream().map(r -> r instanceof Object[] cols ? Arrays.deepToString(cols) : String.valueOf(r))
                .collect(Collectors.joining(",", "[", "]"));
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    // ═════════════════════════════════════════════════════════════════════
    // フィクスチャ
    // ═════════════════════════════════════════════════════════════════════

    private void member(Long userId, ScopeType type, Long scopeId, String role) {
        MembershipTestHelper.insertMembership(em, userId, type, scopeId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, userId, role,
                type == ScopeType.TEAM ? scopeId : null, type == ScopeType.ORGANIZATION ? scopeId : null);
    }

    private Long insertListing(RecruitmentScopeType scopeType, Long scopeId, RecruitmentListingStatus status,
                               Long createdBy, LocalDateTime start) {
        return listingRepository.save(RecruitmentListingEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .categoryId(categoryId)
                .title("DRVIS 募集")
                .participationType(RecruitmentParticipationType.INDIVIDUAL)
                .startAt(start)
                .endAt(start.plusHours(2))
                .applicationDeadline(start.minusDays(1))
                .autoCancelAt(start.minusDays(2))
                .capacity(10)
                .minCapacity(1)
                .status(status)
                .visibility(RecruitmentVisibility.SCOPE_ONLY)
                .location("DRVIS 会場")
                .createdBy(createdBy)
                .build()).getId();
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'DRVIS', 'テスト', 'DRVIS テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name) {
        return insertTeam(name, "PUBLIC");
    }

    private Long insertTeam(String name, String visibility) {
        String unique = name + "-" + System.nanoTime();
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, :visibility, 1, 0, 0, "
                                + "CONCAT('drv-', LEFT(REPLACE(UUID(),'-',''),12)), NOW(), NOW())")
                .setParameter("name", unique)
                .setParameter("visibility", visibility)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", unique)
                .getSingleResult()).longValue();
    }

    private Long insertOrganization(String name) {
        String unique = name + "-" + System.nanoTime();
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                + "CONCAT('drv-o-', LEFT(REPLACE(UUID(),'-',''),12)), NOW(), NOW())")
                .setParameter("name", unique)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", unique)
                .getSingleResult()).longValue();
    }
}
