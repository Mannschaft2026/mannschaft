package com.mannschaft.app.recruitment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.recruitment.entity.RecruitmentCategoryEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentDistributionTargetEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentListingEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentParticipantEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentTemplateEntity;
import com.mannschaft.app.recruitment.repository.RecruitmentCategoryRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentDistributionTargetRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentListingRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentParticipantRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentTemplateRepository;
import com.mannschaft.app.recruitment.service.RecruitmentManageAccessGate;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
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
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261217-1436 募集（札）とテンプレートの管理の認可契約テスト（試練）。
 *
 * <p>マスター御裁可（2026-12-27）: 管理できるのは「在籍中の ADMIN」か「MANAGE_RECRUITMENTS を持つ権限グループに入った在籍中の
 * DEPUTY_ADMIN」だけ（チーム・組織とも）。権限ありの DEPUTY_ADMIN は ADMIN と同じ（ADMIN の札でも操作できる）。
 * 在籍していない ADMIN（user_roles だけ残る）・非所属の SYSTEM_ADMIN は管理者として扱わない。権限を失った作成者は
 * 自分の札でも編集・公開・取り下げできない（Q3）。拒否の応答は今の書き分けを残す（Q6）。</p>
 *
 * <h2>主体 × 経路の応答表（チーム・組織で同じ）</h2>
 * <pre>
 * 主体                                   | 非公開の札        | 公開中の札（PUBLIC・OPEN） | テンプレート PATCH/archive | テンプレート作成・札の作成
 * A（ADMIN）・A2（作成者でない ADMIN）     | 2xx               | 2xx                       | 2xx                        | 201
 * Dp（権限ありの DEPUTY。ADMIN の札でも）  | 2xx               | 2xx                       | 2xx                        | 201
 * Dn・M・S・C（権限を失った作成者）        | 403 COMMON_002    | 403 COMMON_002            | 403 COMMON_002             | 403 COMMON_002
 *   （CMP-261217-1435: 非公開の札が下書きのとき、見られない Dn・M・S は 404 R001。見られる作成者 C だけ 403）
 * X（他スコープ ADMIN）・Z（在籍なし ADMIN）・SA | 404 R001     | 403 COMMON_002            | 404 R313                   | 403 COMMON_002
 * </pre>
 * <p>申込確定だけは是正前の書き分け（Q6）を残し、公開中の札でも部外者には 404 R001（参加者は公開物ではない。W4 の契約）。
 * 非所属 SYSTEM_ADMIN にだけ 403 で存在を知らせていた特別扱いは外す（§3.6）。</p>
 * <p>経路: PATCH・publish・cancel・archive（AC-9/10）、配信対象 GET/PUT・参加者一覧・出席・申込確定（AC-11）、
 * テンプレートの作成・編集・アーカイブ（AC-12）、作成と from-template（AC-13）、me/permissions の
 * canManageRecruitments（AC-14）。拒否時は DB が変わらない。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261217-1436 募集管理 MANAGE_RECRUITMENTS 認可契約テスト")
class RecruitmentManagePermissionContractIT extends AbstractMySqlIntegrationTest {

    private static final String C002 = CommonErrorCode.COMMON_002.getCode();
    private static final String R001 = RecruitmentErrorCode.LISTING_NOT_FOUND.getCode();
    private static final String R313 = RecruitmentErrorCode.TEMPLATE_NOT_FOUND.getCode();

    /** 札の管理経路（AC-9/10/11）。 */
    enum ListingEp {
        UPDATE, PUBLISH, CANCEL, ARCHIVE, DIST_GET, DIST_PUT, PARTICIPANTS, ATTEND, CONFIRM
    }

    /** テンプレートの管理経路（AC-12）。 */
    enum TemplateEp {
        PATCH, ARCHIVE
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
    @Autowired
    private RecruitmentParticipantRepository participantRepository;
    @Autowired
    private RecruitmentDistributionTargetRepository distributionTargetRepository;
    @Autowired
    private RecruitmentTemplateRepository templateRepository;
    @Autowired
    private RecruitmentManageAccessGate manageAccessGate;

    /** 外部境界（Stripe）のみ差し替える（他の recruitment 契約 IT と同じ構成でコンテキストを共有する）。 */
    @MockitoBean
    private com.mannschaft.app.payment.stripe.StripePaymentProvider stripePaymentProvider;

    @PersistenceContext
    private EntityManager em;

    /**
     * 親スコープ（チーム・組織）だけを独立に commit するための取引管理（CMP-261004-1821 の共通ロック以降、Facade は
     * 認可の後に親の生存を PRIMARY の commit 済みの状態で確かめるため、試験の取引の中だけの親は「不在」になる）。
     */
    @Autowired
    private PlatformTransactionManager lifecycleTransactionManager;
    /** この試験が commit した親（ID → slug）。片付けのときに所有を確かめる。 */
    private final Map<Long, String> committedLifecycleTeams = new LinkedHashMap<>();
    private final Map<Long, String> committedLifecycleOrganizations = new LinkedHashMap<>();

    private Long categoryId;
    private Long systemAdminId;
    private final Map<Kind, Fx> fx = new LinkedHashMap<>();

    /** 札 1 件と、その申込確定用（APPLIED）・出席用（CONFIRMED）の参加者。 */
    private record Listing(Long id, Long appliedParticipantId, Long confirmedParticipantId) {
    }

    /** 1 スコープ分のフィクスチャ。 */
    private record Fx(Kind kind, Long scopeId, String slug, Long admin, Long admin2, Long deputyGranted,
                      Long deputyUngranted, Long member, Long supporter, Long otherAdmin, Long roleOnlyAdmin,
                      Long creatorLost, Listing privateListing, Listing publicListing, Long templateId) {

        RecruitmentScopeType scopeType() {
            return kind == Kind.TEAM ? RecruitmentScopeType.TEAM : RecruitmentScopeType.ORGANIZATION;
        }

        String path() {
            return kind == Kind.TEAM ? "teams" : "organizations";
        }

        List<Long> allowed() {
            return List.of(admin, admin2, deputyGranted);
        }

        /** 在籍者で権限なし（403 COMMON_002）。 */
        List<Long> insidersWithoutPermission() {
            return List.of(deputyUngranted, member, supporter, creatorLost);
        }
    }

    @BeforeEach
    void setUp() {
        fx.clear();
        // 親スコープは試験の取引が最初の読み取り（一貫読み取りの snapshot）を行う前に commit しておく
        // （REPEATABLE READ の snapshot より後に commit した親は、試験の取引からは見えないため）。
        Map<Kind, Long[]> parents = new LinkedHashMap<>();
        parents.put(Kind.TEAM, new Long[] {insertTeam("MRPERM チーム"), insertTeam("MRPERM 他チーム")});
        parents.put(Kind.ORGANIZATION,
                new Long[] {insertOrganization("MRPERM 組織"), insertOrganization("MRPERM 他組織")});
        categoryId = categoryRepository.save(RecruitmentCategoryEntity.builder()
                .code("MRPERM_TEST")
                .nameI18nKey("recruitment.category.mrpermTest")
                .defaultParticipationType(RecruitmentParticipationType.INDIVIDUAL)
                .displayOrder(0)
                .isActive(true)
                .build()).getId();
        systemAdminId = insertUser("mrperm-sysadmin@example.com");
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
        for (Kind kind : Kind.values()) {
            fx.put(kind, build(kind, parents.get(kind)[0], parents.get(kind)[1]));
        }
        em.flush();
        em.clear();
    }

    private Fx build(Kind kind, Long scopeId, Long otherScopeId) {
        String p = kind == Kind.TEAM ? "t" : "o";
        ScopeType scopeType = kind == Kind.TEAM ? ScopeType.TEAM : ScopeType.ORGANIZATION;

        Long admin = insertUser("mrperm-" + p + "-admin@example.com");
        Long admin2 = insertUser("mrperm-" + p + "-admin2@example.com");
        Long deputyGranted = insertUser("mrperm-" + p + "-dp@example.com");
        Long deputyUngranted = insertUser("mrperm-" + p + "-dn@example.com");
        Long member = insertUser("mrperm-" + p + "-member@example.com");
        Long supporter = insertUser("mrperm-" + p + "-supporter@example.com");
        Long otherAdmin = insertUser("mrperm-" + p + "-x@example.com");
        Long roleOnlyAdmin = insertUser("mrperm-" + p + "-z@example.com");
        Long creatorLost = insertUser("mrperm-" + p + "-c@example.com");

        member(admin, scopeType, scopeId, "ADMIN");
        member(admin2, scopeType, scopeId, "ADMIN");
        member(deputyGranted, scopeType, scopeId, "DEPUTY_ADMIN");
        member(deputyUngranted, scopeType, scopeId, "DEPUTY_ADMIN");
        MembershipTestHelper.insertMembership(em, member, scopeType, scopeId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, supporter, scopeType, scopeId, RoleKind.SUPPORTER);
        member(otherAdmin, scopeType, otherScopeId, "ADMIN");
        // Z: 在籍（memberships）が無く、ロール（user_roles）の ADMIN だけが残った人
        MembershipTestHelper.insertUserRole(em, roleOnlyAdmin,
                "ADMIN", kind == Kind.TEAM ? scopeId : null, kind == Kind.ORGANIZATION ? scopeId : null);
        // C: 権限ありの DEPUTY として札を作ったあと、権限グループから外れた人（= 権限なしの在籍 DEPUTY）
        member(creatorLost, scopeType, scopeId, "DEPUTY_ADMIN");
        if (kind == Kind.TEAM) {
            MembershipTestHelper.grantTeamDeputyPermission(em, deputyGranted, scopeId,
                    RecruitmentManageAccessGate.MANAGE_RECRUITMENTS);
        } else {
            MembershipTestHelper.grantOrganizationDeputyPermission(em, deputyGranted, scopeId,
                    RecruitmentManageAccessGate.MANAGE_RECRUITMENTS);
        }

        RecruitmentScopeType rst = kind == Kind.TEAM ? RecruitmentScopeType.TEAM : RecruitmentScopeType.ORGANIZATION;
        Listing privateListing = insertListingWithParticipants(rst, scopeId, RecruitmentVisibility.SCOPE_ONLY,
                RecruitmentListingStatus.DRAFT, creatorLost, member);
        Listing publicListing = insertListingWithParticipants(rst, scopeId, RecruitmentVisibility.PUBLIC,
                RecruitmentListingStatus.OPEN, creatorLost, member);
        Long templateId = insertTemplate(rst, scopeId, admin);
        String slug = slugOf(kind, scopeId);
        return new Fx(kind, scopeId, slug, admin, admin2, deputyGranted, deputyUngranted, member, supporter,
                otherAdmin, roleOnlyAdmin, creatorLost, privateListing, publicListing, templateId);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-9/10/11: 札の管理経路
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-9/10/11: 札の PATCH・publish・cancel・archive・配信対象・参加者一覧・出席・申込確定")
    class ListingManagement extends CommittedParentCleanup {

        @ParameterizedTest(name = "{0}")
        @EnumSource(ListingEp.class)
        @DisplayName("ADMIN・作成者でない ADMIN・権限ありの DEPUTY（ADMIN の札でも）は成功（チーム・組織）")
        void 管理者は成功(ListingEp ep) throws Exception {
            for (Fx f : fx.values()) {
                for (Long actor : f.allowed()) {
                    Listing listing = freshListingFor(ep, f);
                    setAuth(actor);
                    ErrorView view = perform(listingEp(ep, listing));
                    assertThat(view.status()).as("%s %s actor=%d %s", f.kind(), ep, actor, view)
                            .isEqualTo(ep == ListingEp.ARCHIVE ? 204 : 200);
                }
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(ListingEp.class)
        @DisplayName("権限なしの在籍者は公開中の札に 403 COMMON_002。下書き（非公開の札）は見られる作成者だけ 403 で、見られない人は 404 R001。DB は変わらない")
        void 在籍者で権限なしは403(ListingEp ep) throws Exception {
            for (Fx f : fx.values()) {
                for (Listing listing : List.of(f.privateListing(), f.publicListing())) {
                    String before = listingFootprint(listing.id());
                    for (Long actor : f.insidersWithoutPermission()) {
                        setAuth(actor);
                        String label = f.kind() + " " + ep + " actor=" + actor + " listing=" + listing.id();
                        if (listing.equals(f.privateListing()) && !actor.equals(f.creatorLost())) {
                            // CMP-261217-1435（マスター御裁可）: 旧テストは下書きにも在籍者全員に 403 COMMON_002 を期待していた。
                            // 下書きは見られない人（管理できず、在籍中の作成者本人でもない人）には存在しない ID と同じ 404 R001
                            // を返す（書き込み・管理系でも下書きの存在を知らせない）。見られる作成者（C）は従来どおり 403。
                            expectError(listingEp(ep, listing), 404, R001, label);
                        } else {
                            expectError(listingEp(ep, listing), 403, C002, label);
                        }
                    }
                    assertThat(listingFootprint(listing.id())).as("%s %s 拒否で DB 不変", f.kind(), ep).isEqualTo(before);
                }
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(ListingEp.class)
        @DisplayName("他スコープの ADMIN・在籍していない ADMIN・非所属 SYSTEM_ADMIN は、非公開の札に 404 R001、公開中の札に 403 COMMON_002（申込確定だけ 404）。DB は変わらない")
        void 部外者は非公開404公開403(ListingEp ep) throws Exception {
            for (Fx f : fx.values()) {
                String beforePrivate = listingFootprint(f.privateListing().id());
                String beforePublic = listingFootprint(f.publicListing().id());
                for (Long actor : List.of(f.otherAdmin(), f.roleOnlyAdmin(), systemAdminId)) {
                    setAuth(actor);
                    expectError(listingEp(ep, f.privateListing()), 404, R001,
                            f.kind() + " " + ep + " 非公開 actor=" + actor);
                    if (ep == ListingEp.CONFIRM) {
                        // 申込確定は是正前の書き分け（Q6）を残す: 参加者は公開物ではないので、公開中の札でも越境は 404（W4 の契約）
                        expectError(listingEp(ep, f.publicListing()), 404, R001,
                                f.kind() + " " + ep + " 公開中 actor=" + actor);
                    } else {
                        expectError(listingEp(ep, f.publicListing()), 403, C002,
                                f.kind() + " " + ep + " 公開中 actor=" + actor);
                    }
                }
                assertThat(listingFootprint(f.privateListing().id())).isEqualTo(beforePrivate);
                assertThat(listingFootprint(f.publicListing().id())).isEqualTo(beforePublic);
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-12: テンプレート
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-12: テンプレートの作成・編集・アーカイブ")
    class TemplateManagement extends CommittedParentCleanup {

        @ParameterizedTest(name = "{0}")
        @EnumSource(TemplateEp.class)
        @DisplayName("ADMIN・作成者でない ADMIN・権限ありの DEPUTY は編集 200・アーカイブ 204（チーム・組織）")
        void 管理者は編集とアーカイブが成功(TemplateEp ep) throws Exception {
            for (Fx f : fx.values()) {
                for (Long actor : f.allowed()) {
                    Long templateId = insertTemplate(f.scopeType(), f.scopeId(), f.admin());
                    em.flush();
                    em.clear();
                    setAuth(actor);
                    ErrorView view = perform(templateEp(ep, templateId));
                    assertThat(view.status()).as("%s %s actor=%d %s", f.kind(), ep, actor, view)
                            .isEqualTo(ep == TemplateEp.ARCHIVE ? 204 : 200);
                }
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(TemplateEp.class)
        @DisplayName("在籍者で権限なしは 403 COMMON_002、他スコープ ADMIN・在籍していない ADMIN・SYSTEM_ADMIN は 404 R313。DB は変わらない")
        void 権限なしの編集とアーカイブは拒否(TemplateEp ep) throws Exception {
            for (Fx f : fx.values()) {
                String before = rows("SELECT * FROM recruitment_templates WHERE id = " + f.templateId());
                for (Long actor : f.insidersWithoutPermission()) {
                    setAuth(actor);
                    expectError(templateEp(ep, f.templateId()), 403, C002, f.kind() + " " + ep + " actor=" + actor);
                }
                for (Long actor : List.of(f.otherAdmin(), f.roleOnlyAdmin(), systemAdminId)) {
                    setAuth(actor);
                    expectError(templateEp(ep, f.templateId()), 404, R313, f.kind() + " " + ep + " actor=" + actor);
                }
                assertThat(rows("SELECT * FROM recruitment_templates WHERE id = " + f.templateId())).isEqualTo(before);
            }
        }

        @Test
        @DisplayName("作成: ADMIN・作成者でない ADMIN・権限ありの DEPUTY は 201、それ以外（Z・SA 含む）は 403 COMMON_002 で作られない")
        void テンプレートの作成() throws Exception {
            for (Fx f : fx.values()) {
                for (Long actor : f.allowed()) {
                    setAuth(actor);
                    ErrorView view = perform(createTemplate(f));
                    assertThat(view.status()).as("%s actor=%d %s", f.kind(), actor, view).isEqualTo(201);
                }
                long before = count("SELECT COUNT(*) FROM recruitment_templates");
                List<Long> denied = new ArrayList<>(f.insidersWithoutPermission());
                denied.addAll(List.of(f.otherAdmin(), f.roleOnlyAdmin(), systemAdminId));
                for (Long actor : denied) {
                    setAuth(actor);
                    expectError(createTemplate(f), 403, C002, f.kind() + " テンプレート作成 actor=" + actor);
                }
                assertThat(count("SELECT COUNT(*) FROM recruitment_templates")).isEqualTo(before);
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-13: 作成と from-template
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-13: 札の作成と from-template")
    class Create extends CommittedParentCleanup {

        @Test
        @DisplayName("在籍していない ADMIN（user_roles だけ残る）は作成・from-template とも 403 COMMON_002 で札は作られない")
        void 在籍していないADMINは作成できない() throws Exception {
            for (Fx f : fx.values()) {
                long before = count("SELECT COUNT(*) FROM recruitment_listings");
                setAuth(f.roleOnlyAdmin());
                expectError(createListing(f), 403, C002, f.kind() + " 作成");
                expectError(fromTemplate(f), 403, C002, f.kind() + " from-template");
                assertThat(count("SELECT COUNT(*) FROM recruitment_listings")).isEqualTo(before);
            }
        }

        @Test
        @DisplayName("ADMIN・作成者でない ADMIN・権限ありの DEPUTY は作成・from-template とも 201（非回帰）")
        void 管理者は作成できる() throws Exception {
            for (Fx f : fx.values()) {
                for (Long actor : f.allowed()) {
                    setAuth(actor);
                    assertThat(perform(createListing(f)).status()).as("%s 作成 actor=%d", f.kind(), actor)
                            .isEqualTo(201);
                    assertThat(perform(fromTemplate(f)).status()).as("%s from-template actor=%d", f.kind(), actor)
                            .isEqualTo(201);
                }
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-14: me/permissions
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-14: me/permissions の canManageRecruitments")
    class MyPermissions extends CommittedParentCleanup {

        @Test
        @DisplayName("チーム・組織とも、ADMIN・作成者でない ADMIN・権限ありの DEPUTY だけ true で、全主体で門の結果と一致する")
        void 門と一致() throws Exception {
            for (Fx f : fx.values()) {
                Map<Long, Boolean> expected = new LinkedHashMap<>();
                for (Long actor : f.allowed()) {
                    expected.put(actor, true);
                }
                for (Long actor : f.insidersWithoutPermission()) {
                    expected.put(actor, false);
                }
                expected.put(f.otherAdmin(), false);
                expected.put(f.roleOnlyAdmin(), false);
                expected.put(systemAdminId, false);
                for (Map.Entry<Long, Boolean> e : expected.entrySet()) {
                    setAuth(e.getKey());
                    MvcResult result = mockMvc.perform(
                            get("/api/v1/" + f.path() + "/{slug}/me/permissions", f.slug())).andReturn();
                    assertThat(result.getResponse().getStatus()).as("%s actor=%d", f.kind(), e.getKey()).isEqualTo(200);
                    JsonNode flag = objectMapper.readTree(result.getResponse().getContentAsString())
                            .path("data").path("canManageRecruitments");
                    assertThat(flag.isBoolean()).as("%s actor=%d: canManageRecruitments が応答に含まれる",
                            f.kind(), e.getKey()).isTrue();
                    assertThat(flag.asBoolean()).as("%s actor=%d", f.kind(), e.getKey()).isEqualTo(e.getValue());
                    assertThat(flag.asBoolean()).as("%s actor=%d: 門と一致", f.kind(), e.getKey())
                            .isEqualTo(manageAccessGate.canManage(e.getKey(), f.scopeType(), f.scopeId()));
                }
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 在籍の基準をチームと組織で揃える（検分指摘 2）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("在籍の基準: SUPPORTER 種別の在籍しか無い ADMIN は管理者扱いしない（チーム・組織とも同じ基準）")
    class SupporterOnlyAdmin extends CommittedParentCleanup {

        /**
         * チームの在籍は「MEMBER 種別・SUPPORTER 行なし・アーカイブなし」（予約の門と同じ）。組織も同じ基準で判定する。
         * 組織で isMember（SUPPORTER を含む）を使うと、SUPPORTER 種別の在籍とロールの ADMIN だけの人が管理者になってしまう。
         */
        @Test
        @DisplayName("ロールは ADMIN でも在籍が SUPPORTER 種別だけなら、門は偽・me/permissions は false・PATCH は公開中に 403 COMMON_002・下書きに 404 R001 で DB 不変")
        void SUPPORTER種別だけのADMINは拒否() throws Exception {
            for (Fx f : fx.values()) {
                ScopeType st = f.kind() == Kind.TEAM ? ScopeType.TEAM : ScopeType.ORGANIZATION;
                Long supporterAdmin = insertUser("mrperm-" + f.kind().name().toLowerCase() + "-supadmin@example.com");
                MembershipTestHelper.insertMembership(em, supporterAdmin, st, f.scopeId(), RoleKind.SUPPORTER);
                MembershipTestHelper.insertUserRole(em, supporterAdmin, "ADMIN",
                        f.kind() == Kind.TEAM ? f.scopeId() : null, f.kind() == Kind.ORGANIZATION ? f.scopeId() : null);
                em.flush();
                em.clear();

                assertThat(manageAccessGate.canManage(supporterAdmin, f.scopeType(), f.scopeId()))
                        .as("%s: SUPPORTER 種別だけの ADMIN は門が偽", f.kind()).isFalse();

                setAuth(supporterAdmin);
                MvcResult result = mockMvc.perform(
                        get("/api/v1/" + f.path() + "/{slug}/me/permissions", f.slug())).andReturn();
                assertThat(objectMapper.readTree(result.getResponse().getContentAsString())
                        .path("data").path("canManageRecruitments").asBoolean(true))
                        .as("%s: me/permissions も false", f.kind()).isFalse();

                // CMP-261217-1435（マスター御裁可）: 非公開の札は下書きで、SUPPORTER 種別の ADMIN は作成者でも管理者でもなく下書きを
                // 見られないので、書き込みも不在と同じ 404 R001 になった（旧: 403 C002）。門が偽で拒否されることの 403 は、
                // 存在を隠さない公開中の札（publicListing）で確かめる。
                String before = listingFootprint(f.privateListing().id());
                expectError(listingEp(ListingEp.UPDATE, f.privateListing()), 404, R001, f.kind() + " SUPPORTER 種別の ADMIN（下書き）");
                assertThat(listingFootprint(f.privateListing().id())).isEqualTo(before);
                String beforePublic = listingFootprint(f.publicListing().id());
                expectError(listingEp(ListingEp.UPDATE, f.publicListing()), 403, C002, f.kind() + " SUPPORTER 種別の ADMIN（公開中）");
                assertThat(listingFootprint(f.publicListing().id())).isEqualTo(beforePublic);
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // リクエスト
    // ═════════════════════════════════════════════════════════════════════

    /** 成功の検証に使う札を、経路の前提状態（下書き・公開中）で新しく作る（作成者は ADMIN）。 */
    private Listing freshListingFor(ListingEp ep, Fx f) {
        RecruitmentListingStatus status = switch (ep) {
            case UPDATE, PUBLISH, ARCHIVE -> RecruitmentListingStatus.DRAFT;
            default -> RecruitmentListingStatus.OPEN;
        };
        Listing listing = insertListingWithParticipants(f.scopeType(), f.scopeId(), RecruitmentVisibility.SCOPE_ONLY,
                status, f.admin(), f.member());
        em.flush();
        em.clear();
        return listing;
    }

    private RequestBuilder listingEp(ListingEp ep, Listing listing) {
        String base = "/api/v1/recruitment-listings/" + listing.id();
        return switch (ep) {
            case UPDATE -> patch(base).contentType(MediaType.APPLICATION_JSON).content(json(Map.of("title", "MRPERM 編集")));
            case PUBLISH -> post(base + "/publish");
            case CANCEL -> post(base + "/cancel").contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("reason", "MRPERM 中止")));
            case ARCHIVE -> post(base + "/archive");
            case DIST_GET -> get(base + "/distribution-targets");
            case DIST_PUT -> put(base + "/distribution-targets").contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("targetTypes", List.of(RecruitmentDistributionTargetType.MEMBERS.name()))));
            case PARTICIPANTS -> get(base + "/participants");
            case ATTEND -> patch(base + "/participants/" + listing.confirmedParticipantId() + "/attend");
            case CONFIRM -> post(base + "/participants/" + listing.appliedParticipantId() + "/confirm");
        };
    }

    private RequestBuilder templateEp(TemplateEp ep, Long templateId) {
        String base = "/api/v1/recruitment-templates/" + templateId;
        return switch (ep) {
            case PATCH -> patch(base).contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("templateName", "MRPERM 編集")));
            case ARCHIVE -> post(base + "/archive");
        };
    }

    private RequestBuilder createTemplate(Fx f) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("templateName", "MRPERM 新規テンプレート");
        body.put("categoryId", categoryId);
        body.put("title", "MRPERM テンプレート募集");
        body.put("participationType", "INDIVIDUAL");
        body.put("defaultCapacity", 10);
        body.put("defaultMinCapacity", 1);
        body.put("defaultDurationMinutes", 120);
        body.put("defaultApplicationDeadlineHours", 24);
        body.put("defaultAutoCancelHours", 48);
        body.put("defaultPaymentEnabled", false);
        body.put("defaultVisibility", "SCOPE_ONLY");
        body.put("defaultLocation", "MRPERM 会場");
        return post("/api/v1/" + f.path() + "/{id}/recruitment-templates", f.scopeId())
                .contentType(MediaType.APPLICATION_JSON).content(json(body));
    }

    private RequestBuilder createListing(Fx f) {
        LocalDateTime start = LocalDateTime.now().plusDays(30).withNano(0);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("categoryId", categoryId);
        body.put("title", "MRPERM 募集");
        body.put("participationType", "INDIVIDUAL");
        body.put("startAt", start.toString());
        body.put("endAt", start.plusHours(2).toString());
        body.put("applicationDeadline", start.minusDays(1).toString());
        body.put("autoCancelAt", start.minusDays(2).toString());
        body.put("capacity", 10);
        body.put("minCapacity", 1);
        body.put("paymentEnabled", false);
        body.put("visibility", "SCOPE_ONLY");
        body.put("location", "MRPERM 会場");
        return post("/api/v1/" + f.path() + "/{id}/recruitment-listings", f.scopeId())
                .contentType(MediaType.APPLICATION_JSON).content(json(body));
    }

    private RequestBuilder fromTemplate(Fx f) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("templateId", f.templateId());
        body.put("startAt", LocalDateTime.now().plusDays(30).withNano(0).toString());
        return post("/api/v1/" + f.path() + "/{id}/recruitment-listings/from-template", f.scopeId())
                .contentType(MediaType.APPLICATION_JSON).content(json(body));
    }

    private String json(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 判定ヘルパー
    // ═════════════════════════════════════════════════════════════════════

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

    /** 札とその配下（参加者・参加履歴・配信対象）を全列そのまま文字列にする。 */
    private String listingFootprint(Long listingId) {
        return String.join("\n",
                rows("SELECT * FROM recruitment_listings WHERE id = " + listingId),
                rows("SELECT * FROM recruitment_participants WHERE listing_id = " + listingId + " ORDER BY id"),
                rows("SELECT * FROM recruitment_participant_history WHERE listing_id = " + listingId + " ORDER BY id"),
                rows("SELECT * FROM recruitment_distribution_targets WHERE listing_id = " + listingId
                        + " ORDER BY id"));
    }

    private String rows(String sql) {
        em.flush();
        em.clear();
        @SuppressWarnings("unchecked")
        List<Object> rows = em.createNativeQuery(sql).getResultList();
        return rows.stream().map(r -> r instanceof Object[] cols ? Arrays.deepToString(cols) : String.valueOf(r))
                .collect(Collectors.joining(",", "[", "]"));
    }

    private long count(String sql) {
        em.flush();
        return ((Number) em.createNativeQuery(sql).getSingleResult()).longValue();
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

    private Listing insertListingWithParticipants(RecruitmentScopeType scopeType, Long scopeId,
                                                  RecruitmentVisibility visibility, RecruitmentListingStatus status,
                                                  Long createdBy, Long participantUserId) {
        LocalDateTime start = LocalDateTime.now().plusDays(30);
        Long listingId = listingRepository.save(RecruitmentListingEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .categoryId(categoryId)
                .title("MRPERM 募集")
                .participationType(RecruitmentParticipationType.INDIVIDUAL)
                .startAt(start)
                .endAt(start.plusHours(2))
                .applicationDeadline(start.minusDays(1))
                .autoCancelAt(start.minusDays(2))
                .capacity(10)
                .minCapacity(1)
                .status(status)
                .visibility(visibility)
                .location("MRPERM 会場")
                .createdBy(createdBy)
                .build()).getId();
        Long applied = insertParticipant(listingId, participantUserId, RecruitmentParticipantStatus.APPLIED);
        Long confirmed = insertParticipant(listingId, participantUserId, RecruitmentParticipantStatus.CONFIRMED);
        distributionTargetRepository.save(RecruitmentDistributionTargetEntity.builder()
                .listingId(listingId)
                .targetType(RecruitmentDistributionTargetType.MEMBERS)
                .build());
        return new Listing(listingId, applied, confirmed);
    }

    private Long insertParticipant(Long listingId, Long userId, RecruitmentParticipantStatus status) {
        return participantRepository.save(RecruitmentParticipantEntity.builder()
                .listingId(listingId)
                .participantType(RecruitmentParticipantType.USER)
                .userId(userId)
                .appliedBy(userId)
                .status(status)
                .appliedAt(LocalDateTime.now().minusDays(1))
                .build()).getId();
    }

    private Long insertTemplate(RecruitmentScopeType scopeType, Long scopeId, Long createdBy) {
        return templateRepository.save(RecruitmentTemplateEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .categoryId(categoryId)
                .templateName("MRPERM テンプレート")
                .title("MRPERM テンプレート募集")
                .defaultLocation("MRPERM 会場")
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
                                + "VALUES (:email, :emailLookup, 'MRPERM', 'テスト', 'MRPERM テスト', 'ACTIVE', "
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
        String unique = name + "-" + System.nanoTime();
        return committedLifecycleFixture().execute(status -> {
            em.createNativeQuery(
                            "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                    + "created_at, updated_at) "
                                    + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                    + "CONCAT('mrp-', LEFT(REPLACE(UUID(),'-',''),12)), NOW(), NOW())")
                    .setParameter("name", unique)
                    .executeUpdate();
            Long id = ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                    .setParameter("name", unique)
                    .getSingleResult()).longValue();
            String slug = (String) em.createNativeQuery("SELECT slug FROM teams WHERE id = :id")
                    .setParameter("id", id).getSingleResult();
            committedLifecycleTeams.put(id, slug);
            return id;
        });
    }

    private Long insertOrganization(String name) {
        String unique = name + "-" + System.nanoTime();
        return committedLifecycleFixture().execute(status -> {
            em.createNativeQuery(
                            "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                    + "supporter_enabled, version, slug, created_at, updated_at) "
                                    + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                    + "CONCAT('mrp-o-', LEFT(REPLACE(UUID(),'-',''),12)), NOW(), NOW())")
                    .setParameter("name", unique)
                    .executeUpdate();
            Long id = ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                    .setParameter("name", unique)
                    .getSingleResult()).longValue();
            String slug = (String) em.createNativeQuery("SELECT slug FROM organizations WHERE id = :id")
                    .setParameter("id", id).getSingleResult();
            committedLifecycleOrganizations.put(id, slug);
            return id;
        });
    }

    /** 親だけを独立 commit し、利用者・募集・参加者などの行は試験の取引の rollback に任せる。 */
    private TransactionTemplate committedLifecycleFixture() {
        TransactionTemplate template = new TransactionTemplate(lifecycleTransactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }

    /** Nested の試験でも、試験の取引の rollback の後にだけ、所有を確かめた親を片付ける。 */
    abstract class CommittedParentCleanup {
        @AfterTransaction
        void cleanParentsAfterNestedRollback() {
            RecruitmentManagePermissionContractIT.this.cleanCommittedLifecycleParents();
        }
    }

    @AfterTransaction
    void cleanCommittedLifecycleParents() {
        committedLifecycleFixture().executeWithoutResult(status -> {
            for (var entry : committedLifecycleTeams.entrySet()) {
                long owned = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM teams WHERE id = :id AND slug = :slug")
                        .setParameter("id", entry.getKey()).setParameter("slug", entry.getValue())
                        .getSingleResult()).longValue();
                assertThat(owned).as("この試験が commit した親の ID と slug が一致する").isEqualTo(1L);
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, "TEAM", entry.getKey());
                em.createNativeQuery("DELETE FROM teams WHERE id = :id AND slug = :slug")
                        .setParameter("id", entry.getKey()).setParameter("slug", entry.getValue()).executeUpdate();
            }
            for (var entry : committedLifecycleOrganizations.entrySet()) {
                long owned = ((Number) em.createNativeQuery(
                                "SELECT COUNT(*) FROM organizations WHERE id = :id AND slug = :slug")
                        .setParameter("id", entry.getKey()).setParameter("slug", entry.getValue())
                        .getSingleResult()).longValue();
                assertThat(owned).as("この試験が commit した親の ID と slug が一致する").isEqualTo(1L);
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, "ORGANIZATION", entry.getKey());
                em.createNativeQuery("DELETE FROM organizations WHERE id = :id AND slug = :slug")
                        .setParameter("id", entry.getKey()).setParameter("slug", entry.getValue()).executeUpdate();
            }
        });
        committedLifecycleTeams.clear();
        committedLifecycleOrganizations.clear();
    }

    private String slugOf(Kind kind, Long scopeId) {
        String table = kind == Kind.TEAM ? "teams" : "organizations";
        return (String) em.createNativeQuery("SELECT slug FROM " + table + " WHERE id = :id")
                .setParameter("id", scopeId).getSingleResult();
    }
}
