package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.PayerRelationship;
import com.mannschaft.app.payment.PaymentItemType;
import com.mannschaft.app.payment.PaymentMethod;
import com.mannschaft.app.payment.PaymentStatus;
import com.mannschaft.app.payment.entity.ContentPaymentGateEntity;
import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261125-2120 ALIC-1 公開ページの記事一覧 {@code /api/v1/public/(teams|organizations)/{id}/posts}:
 * titleHidden の有料記事は、公開詳細で見えない閲覧者には一覧にも出さず、件数にも数えない（試練）。
 *
 * <p><b>本クラスは {@code @Transactional} を付けない</b>。公開一覧（{@code PublicPostQueryService} の一覧 2 メソッド）は
 * 本番では取引を張らずに動く（payment の課金判定へ取引を越境させないため）。テストの外側取引にリクエストが参加すると、
 * 一覧が取引の中で動いてしまい本番の形を測れない。準備データは {@link TransactionTemplate} でコミットし、
 * リクエストは MockMvc 経由で本番と同じく取引の外で処理させる（{@link #setUp} で取引が無いことを確かめる）。
 * データは乱数キーで分離し、消去はしない（Testcontainers の使い捨て DB。{@link BlogPostListPaywallFailureIT} と同じ方式）。
 * もとは {@link BlogPostListScopeVisibilityIT}（クラス全体が {@code @Transactional}）の入れ子クラスだったものを移した。</p>
 *
 * <p>実 Security フィルタ・実 PaymentGateService・実 MySQL を通す。DB・認可・自前 Bean はモックしない
 * （基底の共有コンテキストを使う）。</p>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261125-2120 ALIC-1 公開ページの記事一覧 titleHidden の有料記事の除外（試練・取引外）")
class BlogPostPublicListPaywallIT extends AbstractMySqlIntegrationTest {

    private static final String TEAM_LIST = "/api/v1/public/teams/{teamId}/posts";
    private static final String ORG_LIST = "/api/v1/public/organizations/{slug}/posts";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @PersistenceContext
    private EntityManager em;

    private TransactionTemplate tx;
    private String key;
    private Long teamId;
    private Long orgId;
    private String orgSlug;
    private Long otherTeamId;
    private Long otherOrgId;

    /** チーム・組織の MEMBER で記事の作者。 */
    private Long authorId;
    /** チーム・組織の MEMBER（作者でも管理者でもない・未課金）。 */
    private Long memberId;
    /** どこにも所属しないログイン済みユーザー。 */
    private Long outsiderId;
    /** 別チーム・別組織（他テナント）に所属するユーザー。 */
    private Long foreignId;

    @BeforeEach
    void setUp() {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                .as("公開一覧を本番と同じく取引の外で動かすため、テストは取引を張らない").isFalse();
        tx = new TransactionTemplate(transactionManager);
        key = UUID.randomUUID().toString().substring(0, 8);
        orgSlug = "bpl-o-" + key;
        tx.executeWithoutResult(status -> {
            teamId = TeamOrgFixtureHelper.insertTeam(em, "公開一覧のチーム", "bpl-t-" + key);
            orgId = TeamOrgFixtureHelper.insertOrganization(em, "公開一覧の組織", orgSlug);
            otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "別テナントのチーム", "bpl-ot-" + key);
            otherOrgId = TeamOrgFixtureHelper.insertOrganization(em, "別テナントの組織",
                    "bpl-oo-" + key);

            authorId = saveUser("author");
            memberId = saveUser("member");
            outsiderId = saveUser("outsider");
            foreignId = saveUser("foreign");

            for (Long user : List.of(authorId, memberId)) {
                MembershipTestHelper.insertMembership(em, user, ScopeType.TEAM, teamId, RoleKind.MEMBER);
                MembershipTestHelper.insertMembership(em, user, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
            }
            MembershipTestHelper.insertMembership(em, foreignId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, foreignId, ScopeType.ORGANIZATION, otherOrgId, RoleKind.MEMBER);
            em.flush();
        });
    }

    @Test
    @DisplayName("L1/L3: チームの公開一覧。未ログイン・非所属・未課金メンバー・他テナントには titleHidden 未課金記事の ID もタイトルも出ず、件数は除外後。titleHidden=false のロック中記事は出る（現状維持）")
    void l1_チーム公開一覧は未課金にタイトル秘匿記事を出さない() throws Exception {
        Fixture f = seed(teamId, null);
        for (Long viewer : Arrays.asList(null, outsiderId, memberId, foreignId)) {
            assertListExcludesHidden(TEAM_LIST, teamId, viewer, f, "L1 team viewer=" + viewer);
        }
    }

    @Test
    @DisplayName("L1/L3: 組織の公開一覧も同じ")
    void l1_組織公開一覧も同じ() throws Exception {
        Fixture f = seed(null, orgId);
        for (Long viewer : Arrays.asList(null, outsiderId, memberId, foreignId)) {
            assertListExcludesHidden(ORG_LIST, orgSlug, viewer, f, "L1 org viewer=" + viewer);
        }
    }

    @Test
    @DisplayName("L2: 課金済みの閲覧者には titleHidden 記事も出る（公開詳細と同じ範囲）。件数も含めて数える。チーム・組織とも公開詳細も 200。"
            + "非所属の SYSTEM_ADMIN は迂回せず未課金の非所属者と同一（戦役 Z-A PR4・§3.6）")
    void l2_課金済みには出て非所属のシステム管理者には出ない() throws Exception {
        Fixture team = seed(teamId, null);
        Fixture org = seed(null, orgId);
        Long systemAdminId = tx.execute(status -> {
            Long id = saveUser("sysadmin-l2");
            MembershipTestHelper.insertUserRole(em, id, "SYSTEM_ADMIN", null, null);
            em.flush();
            return id;
        });

        // §3.6: 非所属の運営アカウントは有料ゲートを迂回せず、未課金の非所属者と同じ一覧・件数・詳細 404 になる
        assertListExcludesHidden(TEAM_LIST, teamId, systemAdminId, team, "L2 team SYSTEM_ADMIN");
        assertListExcludesHidden(ORG_LIST, orgSlug, systemAdminId, org, "L2 org SYSTEM_ADMIN");

        for (Long viewer : List.of(team.payerId())) {
            JsonNode body = publicList(TEAM_LIST, teamId, viewer, 0, 20);
            assertThat(sourceIds(body)).as("L2 team viewer=" + viewer)
                    .containsExactlyInAnyOrder(team.openId(), team.lockedId(), team.hiddenId());
            assertThat(body.path("totalElements").asLong()).as("L2 team total viewer=" + viewer).isEqualTo(3);
            // 公開詳細も同じ範囲で 200
            assertThat(detailStatus(TEAM_LIST, teamId, team.hiddenId(), viewer))
                    .as("L2 team detail viewer=" + viewer).isEqualTo(200);
        }
        for (Long viewer : List.of(org.payerId())) {
            JsonNode body = publicList(ORG_LIST, orgSlug, viewer, 0, 20);
            assertThat(sourceIds(body)).as("L2 org viewer=" + viewer)
                    .containsExactlyInAnyOrder(org.openId(), org.lockedId(), org.hiddenId());
            assertThat(body.path("totalElements").asLong()).as("L2 org total viewer=" + viewer).isEqualTo(3);
            // 組織側も公開詳細が同じ範囲で 200
            assertThat(detailStatus(ORG_LIST, orgSlug, org.hiddenId(), viewer))
                    .as("L2 org detail viewer=" + viewer).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("早期判定: titleHidden のゲートが無いスコープ（ロック中だけ）は、未ログインにもゲートなし・ロック中の記事がそのまま出て件数も一致する")
    void e1_隠しうるゲートが無いスコープは素通しで全件出る() throws Exception {
        Long[] ids = tx.execute(status -> {
            BlogPostEntity open = savePost(teamId, null, "e-open-" + UUID.randomUUID());
            BlogPostEntity locked = savePost(teamId, null, "e-locked-" + UUID.randomUUID());
            em.flush();
            addGate(locked.getId(), teamId, null, false);
            em.flush();
            return new Long[] {open.getId(), locked.getId()};
        });

        JsonNode body = publicList(TEAM_LIST, teamId, null, 0, 20);

        assertThat(sourceIds(body)).containsExactlyInAnyOrder(ids[0], ids[1]);
        assertThat(body.path("totalElements").asLong()).isEqualTo(2);
    }

    @Test
    @DisplayName("早期判定: titleHidden=false でも課金項目が論理削除された不整合のゲートは隠しうるゲートとして走査に回し、その記事を一覧から除く（公開詳細も 404）")
    void e2_論理削除された課金項目のゲートは走査して除外する() throws Exception {
        Long[] ids = tx.execute(status -> {
            BlogPostEntity open = savePost(null, orgId, "e-open-" + UUID.randomUUID());
            BlogPostEntity broken = savePost(null, orgId, "e-broken-" + UUID.randomUUID());
            em.flush();
            PaymentItemEntity item = addGate(broken.getId(), null, orgId, false);
            em.flush();
            em.createNativeQuery("UPDATE payment_items SET deleted_at = NOW() WHERE id = :id")
                    .setParameter("id", item.getId()).executeUpdate();
            return new Long[] {open.getId(), broken.getId()};
        });

        JsonNode body = publicList(ORG_LIST, orgSlug, null, 0, 20);

        assertThat(sourceIds(body)).containsExactly(ids[0]);
        assertThat(body.path("totalElements").asLong()).isEqualTo(1);
        assertThat(detailStatus(ORG_LIST, orgSlug, ids[1], null)).isEqualTo(404);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    record Fixture(Long openId, Long hiddenId, String hiddenTitle, Long lockedId, Long payerId) {
    }

    record Outcome(int status, String code) {
    }

    /**
     * titleHidden 未課金の記事が一覧の ID・タイトル・件数・ページ数のどこにも現れないこと、
     * かつ同じ閲覧者には公開詳細も 404 PUBLIC_003 であること（一覧と詳細の判定の一致）。
     */
    private void assertListExcludesHidden(String path, Object scope, Long viewer, Fixture f, String description)
            throws Exception {
        JsonNode body = publicList(path, scope, viewer, 0, 20);
        assertThat(sourceIds(body)).as(description).containsExactlyInAnyOrder(f.openId(), f.lockedId());
        assertThat(body.path("totalElements").asLong()).as(description + " total").isEqualTo(2);
        assertThat(body.toString()).as(description + " title").doesNotContain(f.hiddenTitle());
        // ページ送りしても除外後の件数・ページ数で、秘匿記事は2ページ目にも出ない
        JsonNode page0 = publicList(path, scope, viewer, 0, 1);
        JsonNode page1 = publicList(path, scope, viewer, 1, 1);
        JsonNode page2 = publicList(path, scope, viewer, 2, 1);
        assertThat(page0.path("totalElements").asLong()).as(description + " size=1 total").isEqualTo(2);
        assertThat(page0.path("totalPages").asInt()).as(description + " size=1 pages").isEqualTo(2);
        List<Long> paged = new ArrayList<>();
        paged.addAll(sourceIds(page0));
        paged.addAll(sourceIds(page1));
        assertThat(paged).as(description + " paged").containsExactlyInAnyOrder(f.openId(), f.lockedId());
        assertThat(sourceIds(page2)).as(description + " page2").isEmpty();
        // 同じ閲覧者には公開詳細も見えない（一覧と詳細が同じ範囲）
        MvcResult detail = mockMvc.perform(withViewer(get(path + "/{postId}", scope, f.hiddenId()), viewer))
                .andReturn();
        assertThat(outcome(detail)).as(description + " detail").isEqualTo(new Outcome(404, "PUBLIC_003"));
    }

    /** 公開記事（ゲートなし）・titleHidden ゲート付き（payer だけ課金済み）・titleHidden=false のロック中 を1件ずつ作る。 */
    private Fixture seed(Long team, Long org) {
        return tx.execute(status -> {
            BlogPostEntity open = savePost(team, org, "l-open-" + UUID.randomUUID());
            BlogPostEntity hidden = savePost(team, org, "l-hidden-" + UUID.randomUUID());
            BlogPostEntity locked = savePost(team, org, "l-locked-" + UUID.randomUUID());
            em.flush();
            Long payerId = saveUser("payer-l-" + UUID.randomUUID().toString().substring(0, 6));
            pay(payerId, addGate(hidden.getId(), team, org, true));
            addGate(locked.getId(), team, org, false);
            em.flush();
            return new Fixture(open.getId(), hidden.getId(), hidden.getTitle(), locked.getId(), payerId);
        });
    }

    private JsonNode publicList(String path, Object scope, Long viewer, int page, int size) throws Exception {
        String body = mockMvc.perform(withViewer(get(path, scope)
                        .param("page", Integer.toString(page)).param("size", Integer.toString(size)), viewer))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body);
    }

    private int detailStatus(String listPath, Object scope, Long postId, Long viewer) throws Exception {
        return mockMvc.perform(withViewer(get(listPath + "/{postId}", scope, postId), viewer))
                .andReturn().getResponse().getStatus();
    }

    private MockHttpServletRequestBuilder withViewer(MockHttpServletRequestBuilder request, Long viewer) {
        return viewer == null ? request : request.with(user(viewer.toString()));
    }

    private List<Long> sourceIds(JsonNode body) {
        List<Long> ids = new ArrayList<>();
        for (JsonNode item : body.path("content")) {
            ids.add(item.path("sourceId").asLong());
        }
        return ids;
    }

    private Outcome outcome(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString();
        String code = null;
        if (!body.isBlank()) {
            JsonNode node = objectMapper.readTree(body).path("error").path("code");
            code = node.isMissingNode() || node.isNull() ? null : node.asText();
        }
        return new Outcome(result.getResponse().getStatus(), code);
    }

    private BlogPostEntity savePost(Long team, Long org, String slug) {
        BlogPostEntity post = BlogPostEntity.builder()
                .teamId(team).organizationId(org).authorId(authorId)
                .title("記事 " + slug).slug(slug).body("本文 " + slug)
                .excerpt("要約 " + slug).coverImageUrl("https://example.com/cover/" + slug + ".png")
                .postType(PostType.BLOG).visibility(Visibility.PUBLIC).status(PostStatus.PUBLISHED)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(post);
        return post;
    }

    private PaymentItemEntity addGate(Long postId, Long team, Long org, boolean titleHidden) {
        PaymentItemEntity item = PaymentItemEntity.builder().teamId(team).organizationId(org)
                .name("記事購読 " + postId).type(PaymentItemType.MONTHLY_FEE)
                .amount(BigDecimal.valueOf(100)).build();
        em.persist(item);
        em.persist(ContentPaymentGateEntity.builder().paymentItemId(item.getId()).contentType("POST")
                .contentId(postId).isTitleHidden(titleHidden).createdBy(authorId).build());
        return item;
    }

    private void pay(Long userId, PaymentItemEntity item) {
        em.persist(MemberPaymentEntity.builder().userId(userId).paymentItemId(item.getId())
                .amountPaid(BigDecimal.valueOf(100)).paymentMethod(PaymentMethod.CASH)
                .status(PaymentStatus.PAID).payerUserId(userId).payerRelationship(PayerRelationship.SELF)
                .validFrom(LocalDate.now().minusYears(1)).validUntil(LocalDate.now().plusYears(1))
                .paidAt(LocalDateTime.now()).recordedBy(authorId).build());
    }

    private Long saveUser(String role) {
        UserEntity entity = UserEntity.builder().email("blog-public-list-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("公開一覧 " + role).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }
}
