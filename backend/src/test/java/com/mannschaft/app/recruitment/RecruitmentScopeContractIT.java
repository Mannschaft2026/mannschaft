package com.mannschaft.app.recruitment;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.transaction.AfterTransaction;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.GlobalExceptionHandler;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.recruitment.entity.RecruitmentCategoryEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentListingEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentParticipantEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentPenaltySettingEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentSubcategoryEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentTemplateEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentUserPenaltyEntity;
import com.mannschaft.app.recruitment.repository.RecruitmentCategoryRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentListingRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentParticipantRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentPenaltySettingRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentSubcategoryRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentTemplateRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentUserPenaltyRepository;
import com.mannschaft.app.recruitment.service.RecruitmentMoneyFacade;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 認可番人「裏目付」第二陣・部隊C（乙）— recruitment ドメイン 兄弟EP の認可回帰固定（AC-R7）。
 *
 * <p><b>位置づけ</b>: 本ファイルは<b>穴を塞ぐためのものではない</b>。NO_SHOW 異議解決の越境穴
 * （{@code RecruitmentNoShowScopeContractIT} が扱う）と同じ「スコープ帰属」の論点を持つ兄弟 EP 群が
 * <b>現状すでに安全であること</b>を実 HTTP + 実 MySQL 経路で固定し、将来のリファクタで
 * 帰属検証が落ちたら CI が落ちるようにするのが目的である。挙動は一切変更していない。</p>
 *
 * <p><b>recruitment ドメインの認可モデル</b>: 本ドメインの Controller には {@code @PreAuthorize} が
 * 1 つも存在せず、認可はすべて Service 内の {@code AccessControlService#checkAdminOrAbove} に依存する。
 * 帰属検証の型は次の 2 系統に分かれており、どちらも「越境を許さない」点では等価だが、
 * <b>返るステータス／エラーコードが異なる</b>ため、本テストはその差異ごと固定する。</p>
 *
 * <ol>
 *   <li><b>URL スコープ先行型</b>（{@code attend} / {@code archive} / {@code from-template}）:
 *       パス由来のスコープで {@code checkAdminOrAbove} → その後スコープ済みクエリ
 *       （{@code findByIdAndListingId} / {@code findByIdAndScopeTypeAndScopeId}）または明示的な
 *       スコープ突合（{@code TEMPLATE_SCOPE_MISMATCH}）で対象を絞る。越境 ID は
 *       {@code RECRUITMENT_*}（＝<b>404</b>・不在と同一ステータスで存在秘匿）に畳み込まれる。</li>
 *   <li><b>エンティティ由来型</b>（{@code lift} / {@code confirm}）:
 *       まず対象レコードを引き、<b>レコードから辿った scope</b> に対して {@code checkAdminOrAbove} する。
 *       ペナルティは発動元設定の scope（GLOBAL でも TEAM/ORGANIZATION）を使う。
 *       URL の {@code scopeType}/{@code scopeId}・{@code listingId} は認可に使われない（＝飾り）。
 *       他テナントのレコード ID を差し込んでも、認可が被害者テナント側で評価されるため
 *       攻撃者は管理者ではなく <b>403</b>（{@code COMMON_002}）で弾かれる。</li>
 * </ol>
 *
 * <p><b>期待ステータスの根拠（AC-R8・2026-08-11 是正: ErrorCodeHttpStatusDeclarationGuardTest ロットA）</b>:
 * 従来は {@code GlobalExceptionHandler.ERROR_CODE_STATUS_MAP} に {@code RECRUITMENT_204}/{@code 207}
 * の 2 件のみ登録され、{@code LISTING_NOT_FOUND}（{@code RECRUITMENT_001}）等は
 * {@code Severity.WARN} 既定の 400 にフォールバックしていた（#2468 として保留）。本是正で
 * {@code LISTING_NOT_FOUND} を含む不在系（IDOR 秘匿含む）を他ドメインと同じ 404 に統一した。
 * {@code TEMPLATE_SCOPE_MISMATCH}（{@code RECRUITMENT_314}）は当初「入力不正の性質のため 400 のまま」と
 * していたが、これは誤り（そもそも {@code ERROR_CODE_STATUS_MAP} 未登録で既定 400 に落ちていただけの
 * 登録漏れだった）。不在 {@code RECRUITMENT_313} が 404 である以上、越境を 400 にすると templateId の
 * 列挙で他スコープのテンプレートの実在が判別できるため、<b>404 として明示登録</b>し存在オラクルを閉じた。
 * {@code CommonErrorCode.COMMON_002} は 403 で明示登録されている。</p>
 *
 * <p><b>CMP-260923-0954 W4 で是正</b>: 以下の観察事項のとおり応答が割れていた lift / confirm は、越境を
 * 不在と同一の 404（{@code RECRUITMENT_310} / {@code RECRUITMENT_001}）に揃えた。本ファイルの該当ケースも
 * 404 に改めた（EP 別の詳細な契約は {@code RecruitmentMoneyPenaltyScopeContractIT}）。</p>
 *
 * <p><b>CMP-260923-0954 W5 で是正</b>: attend の部外者（SCOPE_ONLY の非公開募集）は 403 から不在と同一の 404
 * （{@code RECRUITMENT_001}）へ、from-template の他スコープ実在テンプレートは {@code TEMPLATE_SCOPE_MISMATCH} から
 * 不在と同一の {@code TEMPLATE_NOT_FOUND} へ改めた（EP 別の詳細な契約は {@code RecruitmentListingTemplateScopeContractIT}）。</p>
 *
 * <p><b>観察事項（是正前の記録）</b>: エンティティ由来型の 2 EP は、
 * 「越境した実在 ID」が 403 / 「不在 ID」が 404 と<b>応答が分かれる</b>ため、ID の実在が
 * 応答差分から漏れる（実在オラクル）。URL スコープ先行型はいずれも 404 に収束しこの問題がない。
 * 統一の要否は別課題の検討対象として最終報告に挙げる。</p>
 *
 * <p>#3503 で手動解除の公開 HTTP を退役した。旧解除の認可とデータ契約は内部 Facade で引き続き検証し、
 * 新しい欠席免除の公開入力と認可は {@link RecruitmentNoShowWaiverScopeContractIT} が固定する。</p>
 *
 * @see RecruitmentNoShowScopeContractIT NO_SHOW 異議解決の越境穴（根治対象）
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("recruitment 兄弟EP 認可回帰固定（裏目付C・AC-R7）")
class RecruitmentScopeContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private PlatformTransactionManager lifecycleTransactionManager;
    private final java.util.Map<Long, String> committedLifecycleTeams = new java.util.LinkedHashMap<>();
    private final java.util.Map<Long, String> committedLifecycleOrganizations = new java.util.LinkedHashMap<>();


    /** 実在しないリソース ID（実在オラクルの対照）。 */
    private static final long ABSENT_ID = 999_999_999L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private RecruitmentMoneyFacade moneyFacade;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private RecruitmentCategoryRepository categoryRepository;

    @Autowired
    private RecruitmentListingRepository listingRepository;

    @Autowired
    private RecruitmentParticipantRepository participantRepository;

    @Autowired
    private RecruitmentSubcategoryRepository subcategoryRepository;

    @Autowired
    private RecruitmentTemplateRepository templateRepository;

    @Autowired
    private RecruitmentUserPenaltyRepository penaltyRepository;

    @Autowired
    private RecruitmentPenaltySettingRepository penaltySettingRepository;

    @PersistenceContext
    private EntityManager em;

    private Long teamAId;
    private Long teamBId;

    /**
     * 実在する大カテゴリの ID。
     *
     * <p>{@code RecruitmentListingService#create} は {@code categoryRepository.existsById} で
     * カテゴリの実在を検証し、不在なら {@code CATEGORY_NOT_SPECIFIED} を投げる。test profile の
     * schema は Entity 由来で生成され Flyway のシードが走らないため、
     * {@code recruitment_categories} は空である。よって固定値の categoryId を使い回すと
     * from-template の正常系が失敗する。テスト内で実カテゴリを 1 件作って使う。</p>
     *
     * <p>なお {@code CATEGORY_NOT_SPECIFIED} はかつて {@code Severity.ERROR} 既定で HTTP 500 を
     * 返していた（＝存在しない categoryId を送ると 500 になり、実際に CI を落とした）。
     * 2026-07-29 のエラーコード HTTP ステータス契約の全数分類でクライアント起因と分類し、
     * {@code Severity.WARN}（400）へ是正済み。</p>
     */
    private Long categoryId;

    /** teamA の ADMIN（正当な管理者）。 */
    private Long adminAId;
    /** teamA の非管理者メンバー。 */
    private Long memberAId;
    /** teamA の user_roles にだけ ADMIN を持つ主体（memberships の在籍行なし）。 */
    private Long urAdminAId;
    /** teamA の user_roles にだけ DEPUTY_ADMIN を持つ主体（memberships の在籍行なし）。 */
    private Long urDeputyAId;
    /** teamB の ADMIN（越境攻撃者役）。 */
    private Long adminBId;
    /** どこにも所属しない完全な部外者。 */
    private Long outsiderId;

    private Long listingAId;
    private Long listingBId;

    /** listingA の CONFIRMED 参加者（出席チェックの正常系）。 */
    private Long participantAConfirmedId;
    /** listingB の CONFIRMED 参加者（出席チェックの越境 ID）。 */
    private Long participantBConfirmedId;
    /** listingA の APPLIED 参加者（申込確定の正常系）。 */
    private Long participantAAppliedId;
    /** listingB の APPLIED 参加者（申込確定の越境 ID）。 */
    private Long participantBAppliedId;

    private Long subcategoryAId;
    private Long subcategoryBId;
    private Long templateAId;
    private Long templateBId;
    private Long penaltyAId;
    private Long penaltyBId;

    @BeforeEach
    void setUp() {
        teamAId = insertTeam("RCRTSIB チームA");
        teamBId = insertTeam("RCRTSIB チームB");

        adminAId = insertUser("rcrtsib-admin-a@example.com");
        memberAId = insertUser("rcrtsib-member-a@example.com");
        urAdminAId = insertUser("rcrtsib-ur-admin-a@example.com");
        urDeputyAId = insertUser("rcrtsib-ur-deputy-a@example.com");
        adminBId = insertUser("rcrtsib-admin-b@example.com");
        outsiderId = insertUser("rcrtsib-outsider@example.com");

        // isScopeAdmin（user_roles）と isMember（memberships）は別系統のため ADMIN にも両方張る。
        MembershipTestHelper.insertMembership(em, adminAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, memberAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        // user_roles だけの管理者（memberships の行は作らない）。ペナルティ手動解除では管理者として通る。申込確定は CMP-261217-1436 で在籍を要求し部外者扱い
        MembershipTestHelper.insertUserRole(em, urAdminAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertUserRole(em, urDeputyAId, "DEPUTY_ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, adminBId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminBId, "ADMIN", teamBId, null);

        categoryId = insertCategory();

        listingAId = insertListing(teamAId, adminAId);
        listingBId = insertListing(teamBId, adminBId);

        participantAConfirmedId = insertParticipant(
                listingAId, memberAId, RecruitmentParticipantStatus.CONFIRMED);
        participantBConfirmedId = insertParticipant(
                listingBId, adminBId, RecruitmentParticipantStatus.CONFIRMED);
        participantAAppliedId = insertParticipant(
                listingAId, outsiderId, RecruitmentParticipantStatus.APPLIED);
        participantBAppliedId = insertParticipant(
                listingBId, outsiderId, RecruitmentParticipantStatus.APPLIED);

        subcategoryAId = insertSubcategory(teamAId, adminAId);
        subcategoryBId = insertSubcategory(teamBId, adminBId);
        templateAId = insertTemplate(teamAId, adminAId);
        templateBId = insertTemplate(teamBId, adminBId);
        penaltyAId = insertPenalty(memberAId, teamAId);
        penaltyBId = insertPenalty(adminBId, teamBId);

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 1. PATCH /recruitment-listings/{listingId}/participants/{participantId}/attend
    //    （出席チェック・URL スコープ先行型 + findByIdAndListingId のスコープ済みクエリ）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("1. PATCH /recruitment-listings/{listingId}/participants/{participantId}/attend（出席チェック）")
    class MarkAttended extends CommittedParentCleanup {

        /** AC-R7: 別募集の participantId を自募集の URL に差し込むと 404（{@code findByIdAndListingId} が空に畳み込む）。 */
        @Test
        @DisplayName("AC-R7: 正当ADMINが別募集のparticipantIdを差し込むと404（スコープ済みクエリで遮断・存在秘匿）")
        void ac_r7_越境participantIdは404() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(patch("/api/v1/recruitment-listings/{listingId}/participants/{participantId}/attend",
                            listingAId, participantBConfirmedId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code")
                            .value(RecruitmentErrorCode.LISTING_NOT_FOUND.getCode()));
        }

        /** AC-R7: 越境した実在 ID と不在 ID が同一応答（URL スコープ先行型はオラクルが立たない）。 */
        @Test
        @DisplayName("AC-R7: 越境の実在IDと不在IDが同一応答（実在オラクル封じ）")
        void ac_r7_越境IDと不在IDは同一応答() throws Exception {
            setAuth(adminAId);
            String crossTenant = mockMvc.perform(
                            patch("/api/v1/recruitment-listings/{listingId}/participants/{participantId}/attend",
                                    listingAId, participantBConfirmedId))
                    .andExpect(status().isNotFound())
                    .andReturn().getResponse().getContentAsString();
            String absent = mockMvc.perform(
                            patch("/api/v1/recruitment-listings/{listingId}/participants/{participantId}/attend",
                                    listingAId, ABSENT_ID))
                    .andExpect(status().isNotFound())
                    .andReturn().getResponse().getContentAsString();

            assertThat(crossTenant)
                    .as("越境した実在participantIdと不在IDの応答は完全一致でなければならない")
                    .isEqualTo(absent);
        }

        /** AC-R7: 遮断時に別募集の参加者ステータスが書き換わっていない。 */
        @Test
        @DisplayName("AC-R7: 遮断時に別募集の参加者がDB上で書き換わっていない")
        void ac_r7_遮断時に参加者は不変() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(patch("/api/v1/recruitment-listings/{listingId}/participants/{participantId}/attend",
                            listingAId, participantBConfirmedId))
                    .andExpect(status().isNotFound());

            em.flush();
            em.clear();

            assertThat(participantRepository.findById(participantBConfirmedId).orElseThrow().getStatus())
                    .as("越境の出席チェックで teamB の参加者が ATTENDED にされてはならない")
                    .isEqualTo(RecruitmentParticipantStatus.CONFIRMED);
        }

        /** AC-R7: 非管理者メンバーは 403。 */
        @Test
        @DisplayName("AC-R7: 非管理者メンバーは403")
        void ac_r7_非管理者は403() throws Exception {
            setAuth(memberAId);
            mockMvc.perform(patch("/api/v1/recruitment-listings/{listingId}/participants/{participantId}/attend",
                            listingAId, participantAConfirmedId))
                    .andExpect(status().isForbidden());
        }

        /**
         * AC-R7/W5: 部外者は不在と同一の 404（CMP-260923-0954 W5）。
         *
         * <p>listingA は SCOPE_ONLY（非公開物）のため、越境は 403 ではなく不在と同一の 404 {@code RECRUITMENT_001}
         * に畳む（是正前は 403）。EP 別の詳細な契約は {@code RecruitmentListingTemplateScopeContractIT}。</p>
         */
        @Test
        @DisplayName("AC-R7/W5: 部外者は不在と同一の404")
        void ac_r7_部外者は不在と同一の404() throws Exception {
            setAuth(outsiderId);
            String real = mockMvc.perform(
                            patch("/api/v1/recruitment-listings/{listingId}/participants/{participantId}/attend",
                                    listingAId, participantAConfirmedId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value(RecruitmentErrorCode.LISTING_NOT_FOUND.getCode()))
                    .andReturn().getResponse().getContentAsString();
            String absent = mockMvc.perform(
                            patch("/api/v1/recruitment-listings/{listingId}/participants/{participantId}/attend",
                                    ABSENT_ID, participantAConfirmedId))
                    .andExpect(status().isNotFound())
                    .andReturn().getResponse().getContentAsString();
            assertThat(real).as("越境した実在募集と不在募集の応答は完全一致でなければならない").isEqualTo(absent);
        }

        /** AC-R7: 正当 ADMIN の出席チェックは 200（非回帰）。 */
        @Test
        @DisplayName("AC-R7: 正当ADMINの出席チェックは200（非回帰）")
        void ac_r7_正当ADMINは200() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(patch("/api/v1/recruitment-listings/{listingId}/participants/{participantId}/attend",
                            listingAId, participantAConfirmedId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 2. POST /recruitment-listings/{listingId}/participants/{participantId}/confirm
    //    （申込確定・エンティティ由来型）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("2. POST /recruitment-listings/{listingId}/participants/{participantId}/confirm（申込確定）")
    class ConfirmApplication extends CommittedParentCleanup {

        /**
         * AC-R7: 別募集の participantId を差し込んでも越境書き込みは成立しない。
         *
         * <p>本 EP は URL の {@code listingId} を Service に渡さず、participant から辿った listing の
         * scope に対して {@code checkAdminOrAbove} する<b>エンティティ由来型</b>。よって攻撃者は
         * 被害者テナント（teamB）の管理者性を問われ、403 で弾かれる。
         * 「URL と record の不一致を検知しない」構造ではあるが、認可が被害者側で評価されるため
         * テナント越境は成立しない。この性質を回帰として固定する。</p>
         */
        @Test
        @DisplayName("AC-R7/W4: 正当ADMINが別募集のparticipantIdを差し込むと不在と同一の404（CMP-260923-0954 W4）")
        void ac_r7_越境participantIdは404() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(post("/api/v1/recruitment-listings/{listingId}/participants/{participantId}/confirm",
                            listingAId, participantBAppliedId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code")
                            .value(RecruitmentErrorCode.LISTING_NOT_FOUND.getCode()));
        }

        /** AC-R7: 遮断時に別募集の参加者が CONFIRMED に書き換わっていない。 */
        @Test
        @DisplayName("AC-R7: 遮断時に別募集の参加者がDB上で書き換わっていない")
        void ac_r7_遮断時に参加者は不変() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(post("/api/v1/recruitment-listings/{listingId}/participants/{participantId}/confirm",
                            listingAId, participantBAppliedId))
                    .andExpect(status().isNotFound());

            em.flush();
            em.clear();

            assertThat(participantRepository.findById(participantBAppliedId).orElseThrow().getStatus())
                    .as("越境の申込確定で teamB の参加者が CONFIRMED にされてはならない")
                    .isEqualTo(RecruitmentParticipantStatus.APPLIED);
        }

        /** AC-R7: 非管理者メンバーは 403。 */
        @Test
        @DisplayName("AC-R7: 非管理者メンバーは403")
        void ac_r7_非管理者は403() throws Exception {
            setAuth(memberAId);
            mockMvc.perform(post("/api/v1/recruitment-listings/{listingId}/participants/{participantId}/confirm",
                            listingAId, participantAAppliedId))
                    .andExpect(status().isForbidden());
        }

        /** AC-R7/W4: 部外者（応募者本人だが募集スコープに非在籍）は不在と同一の 404。 */
        @Test
        @DisplayName("AC-R7/W4: 部外者は不在と同一の404")
        void ac_r7_部外者は404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/recruitment-listings/{listingId}/participants/{participantId}/confirm",
                            listingAId, participantAAppliedId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code")
                            .value(RecruitmentErrorCode.LISTING_NOT_FOUND.getCode()));
        }

        /**
         * 仕様変更（CMP-261217-1436・マスター御裁可 2026-12-27）: 在籍していない ADMIN / DEPUTY_ADMIN（user_roles だけ残る人）は
         * 管理者として扱わない。旧契約（CMP-260923-0954）は 200 を固定していたが、募集管理の門が在籍を要求するようになったため、
         * 部外者と同じく非公開の募集には不在と同一の 404 になり、参加者は APPLIED のまま変わらない。
         */
        @Test
        @DisplayName("CMP-261217-1436: user_rolesのみのADMIN・DEPUTY_ADMIN（在籍なし）の申込確定は部外者と同じ不在の404で、参加者は変わらない")
        void userRolesOnly管理者は404() throws Exception {
            for (Long actor : List.of(urAdminAId, urDeputyAId)) {
                Long applicantId = insertUser("rcrtsib-applicant-" + actor + "@example.com");
                Long participantId = insertParticipant(listingAId, applicantId, RecruitmentParticipantStatus.APPLIED);
                em.flush();
                em.clear();

                setAuth(actor);
                mockMvc.perform(post("/api/v1/recruitment-listings/{listingId}/participants/{participantId}/confirm",
                                listingAId, participantId))
                        .andExpect(status().isNotFound())
                        .andExpect(jsonPath("$.error.code")
                                .value(RecruitmentErrorCode.LISTING_NOT_FOUND.getCode()));
                em.clear();
                assertThat(participantRepository.findById(participantId).orElseThrow().getStatus())
                        .isEqualTo(RecruitmentParticipantStatus.APPLIED);
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 3. 旧ペナルティ手動解除の内部 Facade 契約
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("3. RecruitmentMoneyFacade のペナルティ手動解除")
    class LiftPenalty extends CommittedParentCleanup {

        @Test
        @DisplayName("AC-R7/W4: 正当ADMINが別スコープのpenaltyIdを差し込むと不在と同じエラー")
        void ac_r7_越境penaltyIdは404() {
            assertLiftRejected(teamAId, penaltyBId, adminAId,
                    RecruitmentErrorCode.PENALTY_NOT_FOUND, HttpStatus.NOT_FOUND);
        }

        @Test
        @DisplayName("AC-R7: 遮断時に別スコープのペナルティがDB上で解除されていない")
        void ac_r7_遮断時にペナルティは不変() {
            assertLiftRejected(teamAId, penaltyBId, adminAId,
                    RecruitmentErrorCode.PENALTY_NOT_FOUND, HttpStatus.NOT_FOUND);

            em.flush();
            em.clear();

            assertThat(penaltyRepository.findById(penaltyBId).orElseThrow().getLiftedAt())
                    .as("越境のペナルティ解除で teamB のペナルティが解除されてはならない")
                    .isNull();
        }

        @Test
        @DisplayName("AC-R7: 非管理者メンバーは COMMON_002")
        void ac_r7_非管理者は403() {
            assertLiftRejected(teamAId, penaltyAId, memberAId, CommonErrorCode.COMMON_002, HttpStatus.FORBIDDEN);
        }

        @Test
        @DisplayName("AC-R7/W4: 部外者は不在と同じエラー")
        void ac_r7_部外者は404() {
            assertLiftRejected(teamAId, penaltyAId, outsiderId,
                    RecruitmentErrorCode.PENALTY_NOT_FOUND, HttpStatus.NOT_FOUND);
        }

        @Test
        @DisplayName("AC-R7: 正当ADMINは手動解除できる")
        void ac_r7_正当ADMINは解除できる() {
            assertThat(moneyFacade.liftPenalty("TEAM", teamAId, penaltyAId, adminAId).getLiftReason())
                    .isEqualTo(PenaltyLiftReason.ADMIN_MANUAL.name());
        }

        @Test
        @DisplayName("GLOBAL ペナルティは発動元スコープのADMINが解除できる")
        void global_発動元ADMINは解除できる() {
            Long globalPenaltyId = insertPenalty(memberAId, teamAId, true);
            em.flush();
            em.clear();

            assertThat(moneyFacade.liftPenalty("TEAM", teamAId, globalPenaltyId, adminAId).getLiftReason())
                    .isEqualTo(PenaltyLiftReason.ADMIN_MANUAL.name());

            em.flush();
            em.clear();
            assertThat(penaltyRepository.findById(globalPenaltyId).orElseThrow().getLiftReason())
                    .isEqualTo(PenaltyLiftReason.ADMIN_MANUAL);
        }

        @Test
        @DisplayName("CMP-260923-0954: user_rolesのみのADMIN・DEPUTY_ADMINも手動解除できる")
        void userRolesOnly管理者は解除できる() {
            for (Long actor : List.of(urAdminAId, urDeputyAId)) {
                Long targetPenaltyId = insertPenalty(memberAId, teamAId);
                em.flush();
                em.clear();

                assertThat(moneyFacade.liftPenalty("TEAM", teamAId, targetPenaltyId, actor).getLiftReason())
                        .isEqualTo(PenaltyLiftReason.ADMIN_MANUAL.name());
            }
        }

        @Test
        @DisplayName("GLOBAL ペナルティは別スコープを指定しても解除されない")
        void global_別スコープADMINは404で不変() {
            Long globalPenaltyId = insertPenalty(memberAId, teamAId, true);
            em.flush();
            em.clear();

            assertLiftRejected(teamBId, globalPenaltyId, adminBId,
                    RecruitmentErrorCode.PENALTY_NOT_FOUND, HttpStatus.NOT_FOUND);

            em.flush();
            em.clear();
            assertThat(penaltyRepository.findById(globalPenaltyId).orElseThrow().getLiftedAt()).isNull();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 4. POST /teams/{teamId}/recruitment-subcategories/{subcategoryId}/archive
    //    （サブカテゴリ論理削除・URL スコープ先行型 + スコープ済みクエリ）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("4. POST /teams/{teamId}/recruitment-subcategories/{subcategoryId}/archive（サブカテゴリ削除）")
    class ArchiveSubcategory extends CommittedParentCleanup {

        /** AC-R7: 別チームの subcategoryId を自チーム URL に差し込むと 404（スコープ済みクエリで遮断・存在秘匿）。 */
        @Test
        @DisplayName("AC-R7: 正当ADMINが別チームのsubcategoryIdを差し込むと404")
        void ac_r7_越境subcategoryIdは404() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/recruitment-subcategories/{subcategoryId}/archive",
                            teamAId, subcategoryBId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code")
                            .value(RecruitmentErrorCode.LISTING_NOT_FOUND.getCode()));
        }

        /** AC-R7: 越境の実在 ID と不在 ID が同一応答（実在オラクル封じ）。 */
        @Test
        @DisplayName("AC-R7: 越境の実在IDと不在IDが同一応答（実在オラクル封じ）")
        void ac_r7_越境IDと不在IDは同一応答() throws Exception {
            setAuth(adminAId);
            String crossTenant = mockMvc.perform(
                            post("/api/v1/teams/{teamId}/recruitment-subcategories/{subcategoryId}/archive",
                                    teamAId, subcategoryBId))
                    .andExpect(status().isNotFound())
                    .andReturn().getResponse().getContentAsString();
            String absent = mockMvc.perform(
                            post("/api/v1/teams/{teamId}/recruitment-subcategories/{subcategoryId}/archive",
                                    teamAId, ABSENT_ID))
                    .andExpect(status().isNotFound())
                    .andReturn().getResponse().getContentAsString();

            assertThat(crossTenant)
                    .as("越境した実在subcategoryIdと不在IDの応答は完全一致でなければならない")
                    .isEqualTo(absent);
        }

        /** AC-R7: 遮断時に別チームのサブカテゴリが論理削除されていない。 */
        @Test
        @DisplayName("AC-R7: 遮断時に別チームのサブカテゴリがDB上で削除されていない")
        void ac_r7_遮断時にサブカテゴリは不変() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/recruitment-subcategories/{subcategoryId}/archive",
                            teamAId, subcategoryBId))
                    .andExpect(status().isNotFound());

            em.flush();
            em.clear();

            assertThat(subcategoryRepository.findById(subcategoryBId))
                    .as("越境の archive で teamB のサブカテゴリが論理削除されてはならない")
                    .isPresent();
        }

        /** AC-R7: 非管理者メンバーは 403。 */
        @Test
        @DisplayName("AC-R7: 非管理者メンバーは403")
        void ac_r7_非管理者は403() throws Exception {
            setAuth(memberAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/recruitment-subcategories/{subcategoryId}/archive",
                            teamAId, subcategoryAId))
                    .andExpect(status().isForbidden());
        }

        /** AC-R7: 別チーム ADMIN は 403。 */
        @Test
        @DisplayName("AC-R7: 別チームADMINは403")
        void ac_r7_別チームADMINは403() throws Exception {
            setAuth(adminBId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/recruitment-subcategories/{subcategoryId}/archive",
                            teamAId, subcategoryAId))
                    .andExpect(status().isForbidden());
        }

        /** AC-R7: 正当 ADMIN の archive は 204（非回帰）。 */
        @Test
        @DisplayName("AC-R7: 正当ADMINのarchiveは204（非回帰）")
        void ac_r7_正当ADMINは204() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/recruitment-subcategories/{subcategoryId}/archive",
                            teamAId, subcategoryAId))
                    .andExpect(status().isNoContent());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 5. POST /teams/{teamId}/recruitment-listings/from-template
    //    （テンプレートから募集作成・URL スコープ先行型 + 明示的スコープ突合）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("5. POST /teams/{teamId}/recruitment-listings/from-template（テンプレートから作成）")
    class CreateFromTemplate extends CommittedParentCleanup {

        /**
         * AC-R7/W5（C3）: 別チームの templateId を自チーム URL で使おうとすると、不在と完全一致の 404
         * （{@code TEMPLATE_NOT_FOUND}）。
         *
         * <p>是正前は {@code TEMPLATE_SCOPE_MISMATCH}（404）で、ステータスは揃っていたがコードとメッセージが
         * 不在 {@code TEMPLATE_NOT_FOUND} と割れており、templateId の列挙で他スコープのテンプレートの実在が
         * 判別できた（CMP-260923-0954 W5 で是正）。</p>
         */
        @Test
        @DisplayName("AC-R7/W5: 正当ADMINが別チームのtemplateIdを使うと不在と同一の404（TEMPLATE_NOT_FOUND）")
        void ac_r7_越境templateIdは不在と同一の404() throws Exception {
            setAuth(adminAId);
            String crossScope = mockMvc.perform(
                            post("/api/v1/teams/{teamId}/recruitment-listings/from-template", teamAId)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(objectMapper.writeValueAsString(fromTemplateBody(templateBId))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code")
                            .value(RecruitmentErrorCode.TEMPLATE_NOT_FOUND.getCode()))
                    .andReturn().getResponse().getContentAsString();
            String absent = mockMvc.perform(
                            post("/api/v1/teams/{teamId}/recruitment-listings/from-template", teamAId)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(objectMapper.writeValueAsString(fromTemplateBody(ABSENT_ID))))
                    .andExpect(status().isNotFound())
                    .andReturn().getResponse().getContentAsString();
            assertThat(crossScope).as("他スコープの実在 templateId と不在 templateId の応答は完全一致でなければならない")
                    .isEqualTo(absent);
        }

        /** AC-R7: 非管理者メンバーは 403。 */
        @Test
        @DisplayName("AC-R7: 非管理者メンバーは403")
        void ac_r7_非管理者は403() throws Exception {
            setAuth(memberAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/recruitment-listings/from-template", teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(fromTemplateBody(templateAId))))
                    .andExpect(status().isForbidden());
        }

        /** AC-R7: 別チーム ADMIN は 403。 */
        @Test
        @DisplayName("AC-R7: 別チームADMINは403")
        void ac_r7_別チームADMINは403() throws Exception {
            setAuth(adminBId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/recruitment-listings/from-template", teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(fromTemplateBody(templateAId))))
                    .andExpect(status().isForbidden());
        }

        /** AC-R7: 正当 ADMIN が自チームのテンプレートから作成すると 201（非回帰）。 */
        @Test
        @DisplayName("AC-R7: 正当ADMINの自チームテンプレート利用は201（非回帰）")
        void ac_r7_正当ADMINは201() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/recruitment-listings/from-template", teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(fromTemplateBody(templateAId))))
                    .andExpect(status().isCreated());
        }

        @Test
        @DisplayName("場所未設定のテンプレートは400となり募集を作成しない")
        void 場所未設定のテンプレートは400で募集を作成しない() throws Exception {
            assertInvalidTemplateLocation(null);
        }

        @Test
        @DisplayName("場所が空白のテンプレートは400となり募集を作成しない")
        void 場所が空白のテンプレートは400で募集を作成しない() throws Exception {
            assertInvalidTemplateLocation("   ");
        }

        private void assertInvalidTemplateLocation(String location) throws Exception {
            Long invalidTemplateId = insertTemplate(teamAId, adminAId, location);
            em.flush();
            em.clear();
            long listingCountBefore = listingRepository.count();

            setAuth(adminAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/recruitment-listings/from-template", teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(fromTemplateBody(invalidTemplateId))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("COMMON_001"))
                    .andExpect(jsonPath("$.error.fieldErrors[0].field").value("location"));

            assertThat(listingRepository.count()).isEqualTo(listingCountBefore);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 6. GET /teams/{teamId}/recruitment-subcategories — 認可根治戦役 Wave7
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("6. GET /teams/{teamId}/recruitment-subcategories（認可根治 Wave7）")
    class ListSubcategories extends CommittedParentCleanup {

        /**
         * 認可根治戦役 Wave7: 兄弟の {@code RecruitmentSubcategoryService#create}/{@code archive}
         * と同一スコープの {@code checkMembership} を敷いた（読取＝会員・変更＝ADMINの通例）。
         */
        @Test
        @DisplayName("非会員のサブカテゴリ一覧取得は403")
        void 非会員のサブカテゴリ一覧取得は403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/recruitment-subcategories", teamAId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("一般メンバー(非ADMIN)のサブカテゴリ一覧取得は200")
        void 一般メンバーのサブカテゴリ一覧取得は200() throws Exception {
            setAuth(memberAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/recruitment-subcategories", teamAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 7. ErrorCode ステータス写像是正ロットA — 追加登録した 404 秘匿の契約固定
    //    （RECRUITMENT_313 TEMPLATE_NOT_FOUND / RECRUITMENT_310 PENALTY_NOT_FOUND。
    //     001 LISTING_NOT_FOUND は上記セクション1/4で・309 NO_SHOW_RECORD_NOT_FOUND は
    //     RecruitmentNoShowScopeContractIT で既に固定済み）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("7. ロットA追加404: template / penalty")
    class LotAAdditionalNotFound extends CommittedParentCleanup {

        @Test
        @DisplayName("TEMPLATE_NOT_FOUND(RECRUITMENT_313): 不在templateIdの取得は404")
        void template_不在idの取得は404() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(get("/api/v1/recruitment-templates/{id}", 999_999_999L))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code")
                            .value(RecruitmentErrorCode.TEMPLATE_NOT_FOUND.getCode()));
        }

        @Test
        @DisplayName("PENALTY_NOT_FOUND(RECRUITMENT_310): Facade は不在penaltyIdを拒否")
        void penalty_不在idの解除は404() {
            assertLiftRejected(teamAId, ABSENT_ID, adminAId,
                    RecruitmentErrorCode.PENALTY_NOT_FOUND, HttpStatus.NOT_FOUND);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void assertLiftRejected(Long scopeId, Long penaltyId, Long actorId,
                                    ErrorCode expectedCode, HttpStatus expectedStatus) {
        BusinessException error = assertThrows(BusinessException.class,
                () -> moneyFacade.liftPenalty("TEAM", scopeId, penaltyId, actorId));
        assertThat(error.getErrorCode()).isEqualTo(expectedCode);
        assertThat(error.getHttpStatusOverride()).isNull();
        assertThat(GlobalExceptionHandler.resolveStatus(error.getErrorCode())).isEqualTo(expectedStatus);
    }

    private Map<String, Object> fromTemplateBody(Long templateId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("templateId", templateId);
        body.put("startAt", LocalDateTime.now().plusDays(30).toString());
        return body;
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    /**
     * 大カテゴリを 1 件作る。
     *
     * <p>{@code code} は unique 制約付きなので、他テストと衝突しないドメイン固有のプレフィックスを使う。</p>
     */
    private Long insertCategory() {
        return categoryRepository.save(RecruitmentCategoryEntity.builder()
                .code("RCRTSIB_TEST")
                .nameI18nKey("recruitment.category.rcrtsibTest")
                .defaultParticipationType(RecruitmentParticipationType.INDIVIDUAL)
                .displayOrder(0)
                .isActive(true)
                .build()).getId();
    }

    private Long insertListing(Long teamId, Long createdBy) {
        LocalDateTime start = LocalDateTime.now().plusDays(30);
        return listingRepository.save(RecruitmentListingEntity.builder()
                .scopeType(RecruitmentScopeType.TEAM)
                .scopeId(teamId)
                .categoryId(categoryId)
                .title("RCRTSIB 募集")
                .participationType(RecruitmentParticipationType.INDIVIDUAL)
                .startAt(start)
                .endAt(start.plusHours(2))
                .applicationDeadline(start.minusDays(1))
                .autoCancelAt(start.minusDays(2))
                .capacity(10)
                .minCapacity(1)
                .status(RecruitmentListingStatus.OPEN)
                .createdBy(createdBy)
                .build()).getId();
    }

    private Long insertParticipant(Long listingId, Long userId, RecruitmentParticipantStatus status) {
        return participantRepository.save(RecruitmentParticipantEntity.builder()
                .listingId(listingId)
                .participantType(RecruitmentParticipantType.USER)
                .userId(userId)
                .appliedBy(userId)
                .status(status)
                .build()).getId();
    }

    private Long insertSubcategory(Long teamId, Long createdBy) {
        return subcategoryRepository.save(RecruitmentSubcategoryEntity.builder()
                .categoryId(categoryId)
                .scopeType(RecruitmentScopeType.TEAM)
                .scopeId(teamId)
                .name("RCRTSIB サブカテゴリ")
                .displayOrder(0)
                .createdBy(createdBy)
                .build()).getId();
    }

    private Long insertTemplate(Long teamId, Long createdBy) {
        return insertTemplate(teamId, createdBy, "Test venue");
    }

    private Long insertTemplate(Long teamId, Long createdBy, String defaultLocation) {
        return templateRepository.save(RecruitmentTemplateEntity.builder()
                .scopeType(RecruitmentScopeType.TEAM)
                .scopeId(teamId)
                .categoryId(categoryId)
                .templateName("RCRTSIB テンプレート")
                .title("RCRTSIB テンプレート募集")
                .defaultLocation(defaultLocation)
                .createdBy(createdBy)
                .build()).getId();
    }

    private Long insertPenalty(Long userId, Long teamId) {
        return insertPenalty(userId, teamId, false);
    }

    private Long insertPenalty(Long userId, Long teamId, boolean global) {
        // 実DBは同ドメインFKで発動元設定の存在を要求する。固定IDの架空設定を使わない。
        RecruitmentPenaltySettingEntity setting = penaltySettingRepository
                .findByScopeTypeAndScopeId(RecruitmentScopeType.TEAM, teamId)
                .orElseGet(() -> penaltySettingRepository.save(RecruitmentPenaltySettingEntity.builder()
                        .scopeType(RecruitmentScopeType.TEAM).scopeId(teamId).build()));
        return penaltyRepository.save(RecruitmentUserPenaltyEntity.builder()
                .userId(userId)
                .scopeType(global ? RecruitmentScopeType.GLOBAL : RecruitmentScopeType.TEAM)
                .scopeId(global ? null : teamId)
                .triggeredBySettingId(setting.getId())
                .triggeredNoShowCount(3)
                .startedAt(LocalDateTime.now().minusDays(1))
                .expiresAt(LocalDateTime.now().plusDays(30))
                .build()).getId();
    }

    private Long insertUser(String email) {
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'RCRTSIB', 'テスト', 'RCRTSIB テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", com.mannschaft.app.support.test.MembershipTestHelper.userEmailColumns(em, email).ciphertext())
                .setParameter("emailLookup", com.mannschaft.app.support.test.MembershipTestHelper.userEmailColumns(em, email).lookup())
                .executeUpdate();
        return com.mannschaft.app.support.test.MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name) {
        return committedLifecycleFixture().execute(status -> {
            em.createNativeQuery(
                            "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                    + "created_at, updated_at) "
                                    + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                    + "CONCAT('rcrts-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                    .setParameter("name", name)
                    .executeUpdate();
            Long id = ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                    .setParameter("name", name)
                    .getSingleResult()).longValue();
            String slug = (String) em.createNativeQuery("SELECT slug FROM teams WHERE id = :id")
                    .setParameter("id", id).getSingleResult();
            committedLifecycleTeams.put(id, slug);
            return id;
        });
    }
    /** 親だけを独立commitし、利用者・募集・参加行は既存テストTXのrollbackに任せる。 */
    private TransactionTemplate committedLifecycleFixture() {
        TransactionTemplate template = new TransactionTemplate(lifecycleTransactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }

    /** Nestedでも業務TXのrollback後にだけ、所有を確認した親を片付ける。 */
    abstract class CommittedParentCleanup {
        @AfterTransaction
        void cleanParentsAfterNestedRollback() {
            RecruitmentScopeContractIT.this.cleanCommittedLifecycleParents();
        }
    }

    @AfterTransaction
    void cleanCommittedLifecycleParents() {
        committedLifecycleFixture().executeWithoutResult(status -> {
            for (var entry : committedLifecycleTeams.entrySet()) {
                long owned = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM teams WHERE id = :id AND slug = :slug")
                        .setParameter("id", entry.getKey()).setParameter("slug", entry.getValue()).getSingleResult()).longValue();
                assertThat(owned).as("この試験がcommitした親のIDとslugが一致する").isEqualTo(1L);
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, "TEAM", entry.getKey());
                em.createNativeQuery("DELETE FROM teams WHERE id = :id AND slug = :slug")
                        .setParameter("id", entry.getKey()).setParameter("slug", entry.getValue()).executeUpdate();
            }
            for (var entry : committedLifecycleOrganizations.entrySet()) {
                long owned = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM organizations WHERE id = :id AND slug = :slug")
                        .setParameter("id", entry.getKey()).setParameter("slug", entry.getValue()).getSingleResult()).longValue();
                assertThat(owned).as("この試験がcommitした親のIDとslugが一致する").isEqualTo(1L);
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, "ORGANIZATION", entry.getKey());
                em.createNativeQuery("DELETE FROM organizations WHERE id = :id AND slug = :slug")
                        .setParameter("id", entry.getKey()).setParameter("slug", entry.getValue()).executeUpdate();
            }
        });
        committedLifecycleTeams.clear();
        committedLifecycleOrganizations.clear();
    }

}
