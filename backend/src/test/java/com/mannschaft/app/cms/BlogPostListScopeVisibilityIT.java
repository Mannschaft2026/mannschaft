package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.entity.BlogPostReactionEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.PayerRelationship;
import com.mannschaft.app.payment.PaymentItemType;
import com.mannschaft.app.payment.PaymentMethod;
import com.mannschaft.app.payment.PaymentStatus;
import com.mannschaft.app.payment.entity.ContentPaymentGateEntity;
import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.social.FollowerType;
import com.mannschaft.app.social.entity.FollowEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261007-2052 非所属者のチームブログ一覧（試練）。
 *
 * <p>実 Security フィルタ（{@code @AutoConfigureMockMvc} 既定 = addFilters=true）・実 F00 Resolver・
 * 実 PaymentGateService・実 MySQL を通す。DB・認可・自前 Bean はモックしない（課金判定の例外注入だけは
 * {@link BlogPostListPaywallFailureIT} に分離し、本クラスは基底の共有コンテキストを使う）。</p>
 *
 * <p>正本: 受け入れ条件 AC-1〜AC-16（御裁可 2026-10-07）。HTTP の件数は {@code meta.total} で検証する。
 * 一覧 {@code GET /api/v1/blog/posts?teamId|organizationId=} と詳細
 * {@code GET /api/v1/blog/posts/{slug}?teamId|organizationId=} を対象とする。</p>
 *
 * <p>存在秘匿の期待値（AC-8/AC-9）: 一覧は「不存在 slug の現行応答」＝チーム {@code 404 CMS_024}、
 * 組織 {@code 404 CMS_025} に揃える前提。詳細は殿の裁定により 404 CMS_001 に統一し、
 * 「不存在チームを数値で指定した詳細の応答」との一致を検査する。Codex 検分後の裁定（2026-10-08）で、
 * 詳細の {@code teamId}/{@code organizationId} に slug を渡す経路も同じ応答に揃える
 * （グローバルの slug 変換器に任せると不在 slug だけ COMMON_005 になる存在オラクルだったため）。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261007-2052 非所属者のブログ一覧 可視性契約（試練）")
class BlogPostListScopeVisibilityIT extends AbstractMySqlIntegrationTest {

    private static final String LIST = "/api/v1/blog/posts";
    private static final String DETAIL = "/api/v1/blog/posts/{slug}";
    private static final long MISSING_ID = 999_999_999L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @PersistenceContext
    private EntityManager em;

    private String key;
    private Long teamId;
    private String teamSlug;
    private Long orgId;
    private String orgSlug;
    private Long otherTeamId;
    private Long otherOrgId;

    /** チーム・組織の MEMBER で記事の作者。 */
    private Long authorId;
    /** チーム・組織の MEMBER（作者でも管理者でもない）。 */
    private Long memberId;
    /** どこにも所属しない・作者でも フォロワーでも 購入者でも SYSTEM_ADMIN でもないログイン済みユーザー。 */
    private Long outsiderId;
    /** 別チーム・別組織（他テナント）に所属するユーザー。 */
    private Long foreignId;

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        teamSlug = "blog-list-team-" + key;
        orgSlug = "blog-list-org-" + key;
        teamId = TeamOrgFixtureHelper.insertTeam(em, "ブログ一覧のチーム", teamSlug);
        orgId = TeamOrgFixtureHelper.insertOrganization(em, "ブログ一覧の組織", orgSlug);
        otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "別テナントのチーム", "blog-list-other-team-" + key);
        otherOrgId = TeamOrgFixtureHelper.insertOrganization(em, "別テナントの組織", "blog-list-other-org-" + key);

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
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1〜AC-3: 非所属者の一覧（チーム）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("非所属者のチーム一覧")
    class OutsiderTeamList {

        @Test
        @DisplayName("AC-1: 非所属ユーザーは PUBLIC チームの一覧で 200・PUBLISHED×PUBLIC 記事のみを受け取る")
        void ac1_非所属者は公開記事のみ受け取る() throws Exception {
            String first = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
            String second = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
            teamPost(Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            teamPost(Visibility.PUBLIC, PostStatus.DRAFT);
            em.flush();

            JsonNode body = okList(outsiderId, "teamId", teamId.toString(), null, null);

            assertThat(body.path("meta").path("total").asLong()).isEqualTo(2);
            assertThat(slugs(body)).containsExactlyInAnyOrder(first, second);
            for (JsonNode item : body.path("data")) {
                assertThat(item.path("meta").path("visibility").asText()).isEqualTo("PUBLIC");
                assertThat(item.path("meta").path("status").asText()).isEqualTo("PUBLISHED");
                // stripBody は body を null にするため JSON には "body": null が出うる。欠落または null を許し、
                // 本文の中身（"本文 ..."）が返らないことを検証する。
                assertAbsentOrNull(item.path("content"), "body", "一覧は本文を返さない");
                assertThat(item.toString()).doesNotContain("本文 ");
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Visibility.class, names = {
                "MEMBERS_ONLY", "SUPPORTERS_AND_ABOVE", "MEMBERS_AND_ABOVE", "ADMINS_AND_ABOVE",
                "SCOPE_AFFILIATED", "PRIVATE", "FOLLOWERS_ONLY", "CUSTOM_TEMPLATE", "CUSTOM"})
        @DisplayName("AC-2: 非所属者には PUBLIC 以外の公開範囲の記事が返らず meta.total にも数えない")
        void ac2_非公開範囲は返らず数えない(Visibility visibility) throws Exception {
            String visible = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
            BlogPostEntity hidden = teamPost(visibility, PostStatus.PUBLISHED);
            if (visibility == Visibility.CUSTOM) {
                // ゲートなしの CUSTOM は誰でも解錠になる（PaymentGateService: ゲートなし=accessible）。
                // 「購入者でない非所属者」を成立させるため、未払いの課金ゲートを付ける。
                addGate(hidden.getId(), teamId, null, false);
            }
            em.flush();

            JsonNode body = okList(outsiderId, "teamId", teamId.toString(), null, null);

            assertThat(body.path("meta").path("total").asLong()).isEqualTo(1);
            assertThat(slugs(body)).containsExactly(visible);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = PostStatus.class, names = {
                "DRAFT", "PENDING_REVIEW", "PENDING_SELF_REVIEW", "REJECTED", "ARCHIVED"})
        @DisplayName("AC-3: 非所属者には PUBLISHED 以外の状態の記事が visibility=PUBLIC でも返らず数えない")
        void ac3_非公開状態は返らず数えない(PostStatus status) throws Exception {
            String visible = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
            teamPost(Visibility.PUBLIC, status);
            em.flush();

            JsonNode body = okList(outsiderId, "teamId", teamId.toString(), null, null);

            assertThat(body.path("meta").path("total").asLong()).isEqualTo(1);
            assertThat(slugs(body)).containsExactly(visible);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-4: 所属者・作者の従来挙動
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("所属者・作者の従来挙動")
    class MemberAndAuthor {

        @Test
        @DisplayName("AC-4a: チームメンバーには従来どおり MEMBERS_ONLY を含む可視記事が返る")
        void ac4a_メンバーにはMEMBERS_ONLYが返る() throws Exception {
            String pub = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
            String membersOnly = teamPost(Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED).getSlug();
            teamPost(Visibility.PUBLIC, PostStatus.DRAFT); // 作者の下書きはメンバーにも見えない
            em.flush();

            JsonNode body = okList(memberId, "teamId", teamId.toString(), null, null);

            assertThat(body.path("meta").path("total").asLong()).isEqualTo(2);
            assertThat(slugs(body)).containsExactlyInAnyOrder(pub, membersOnly);
        }

        @Test
        @DisplayName("AC-4b: 作者本人には自分の DRAFT が返る")
        void ac4b_作者には自分の下書きが返る() throws Exception {
            String pub = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
            String draft = teamPost(Visibility.MEMBERS_ONLY, PostStatus.DRAFT).getSlug();
            em.flush();

            JsonNode body = okList(authorId, "teamId", teamId.toString(), null, null);

            assertThat(body.path("meta").path("total").asLong()).isEqualTo(2);
            assertThat(slugs(body)).containsExactlyInAnyOrder(pub, draft);
        }

        @Test
        @DisplayName("存在オラクル: 同じチームのメンバーが他人の下書きを slug で引いても、不存在 slug と同一応答（404 CMS_001・同一メッセージ）")
        void 他人の下書きはslug詳細で不存在と同一応答() throws Exception {
            String draft = teamPost(Visibility.MEMBERS_ONLY, PostStatus.DRAFT).getSlug();
            String publicVisibilityDraft = teamPost(Visibility.PUBLIC, PostStatus.DRAFT).getSlug();
            em.flush();

            Outcome missing = outcome(detail(memberId, "no-such-slug-" + key, "teamId", teamId));
            assertThat(missing).isEqualTo(new Outcome(404, "CMS_001"));
            String missingMessage = objectMapper.readTree(missing.body()).path("error").path("message").asText();
            assertThat(missingMessage).isNotBlank();

            for (String slug : List.of(draft, publicVisibilityDraft)) {
                Outcome actual = outcome(detail(memberId, slug, "teamId", teamId));
                assertThat(actual).as(slug).isEqualTo(new Outcome(404, "CMS_001"));
                assertThat(objectMapper.readTree(actual.body()).path("error").path("message").asText())
                        .as(slug).isEqualTo(missingMessage);
            }
            // 作者本人は自分の下書きを従来どおり取得できる
            assertThat(detail(authorId, draft, "teamId", teamId).getResponse().getStatus()).isEqualTo(200);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 存在オラクル（CMP-261124-2156）: 他人の下書きの ID・slug を引いても、不存在と同一応答
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("存在オラクル: 閲覧不可の記事は ID・slug のどの経路でも不存在と同一応答")
    class InvisibleIsIndistinguishableFromMissing {

        @Test
        @DisplayName("リビジョン一覧: 他人の下書きの ID と不存在 ID が同一応答（404 CMS_001・同一メッセージ）、作者本人は 200")
        void リビジョン一覧は不存在と同一応答() throws Exception {
            BlogPostEntity draft = teamPost(Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            em.flush();

            Outcome missing = outcome(mockMvc.perform(get(LIST + "/{id}/revisions", MISSING_ID)
                    .with(user(memberId.toString()))).andReturn());
            Outcome actual = outcome(mockMvc.perform(get(LIST + "/{id}/revisions", draft.getId())
                    .with(user(memberId.toString()))).andReturn());

            assertSameAsMissing(missing, actual, "revisions");
            assertThat(mockMvc.perform(get(LIST + "/{id}/revisions", draft.getId())
                    .with(user(authorId.toString()))).andReturn().getResponse().getStatus()).isEqualTo(200);
        }

        @Test
        @DisplayName("みたよ！追加: 他人の下書きの ID と不存在 ID が同一応答（404 CMS_001・同一メッセージ）、閲覧可能な記事は 201")
        void みたよ追加は不存在と同一応答() throws Exception {
            BlogPostEntity draft = teamPost(Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            BlogPostEntity visible = teamPost(Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            em.flush();

            Outcome missing = outcome(mockMvc.perform(post(LIST + "/{postId}/reactions", MISSING_ID)
                    .with(user(memberId.toString()))).andReturn());
            Outcome actual = outcome(mockMvc.perform(post(LIST + "/{postId}/reactions", draft.getId())
                    .with(user(memberId.toString()))).andReturn());

            assertSameAsMissing(missing, actual, "POST reactions");
            assertThat(mockMvc.perform(post(LIST + "/{postId}/reactions", visible.getId())
                    .with(user(memberId.toString()))).andReturn().getResponse().getStatus()).isEqualTo(201);
        }

        @Test
        @DisplayName("みたよ！削除: 他人の下書きの ID と不存在 ID が同一応答（404 CMS_001・同一メッセージ）")
        void みたよ削除は不存在と同一応答() throws Exception {
            BlogPostEntity draft = teamPost(Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            em.flush();

            Outcome missing = outcome(mockMvc.perform(delete(LIST + "/{postId}/reactions", MISSING_ID)
                    .with(user(memberId.toString()))).andReturn());
            Outcome actual = outcome(mockMvc.perform(delete(LIST + "/{postId}/reactions", draft.getId())
                    .with(user(memberId.toString()))).andReturn());

            assertSameAsMissing(missing, actual, "DELETE reactions");
        }

        @Test
        @DisplayName("組織スコープの slug 詳細: 他人の下書きの slug と不存在 slug が同一応答（404 CMS_001・同一メッセージ）、作者本人は 200")
        void 組織slug詳細は不存在と同一応答() throws Exception {
            BlogPostEntity draft = orgPost(Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            em.flush();

            Outcome missing = outcome(detail(memberId, "no-such-slug-" + key, "organizationId", orgId));
            Outcome actual = outcome(detail(memberId, draft.getSlug(), "organizationId", orgId));

            assertSameAsMissing(missing, actual, "organization slug");
            assertThat(detail(authorId, draft.getSlug(), "organizationId", orgId).getResponse().getStatus())
                    .isEqualTo(200);
        }

        @Test
        @DisplayName("個人ブログの slug 詳細（/users/{id}/blog/posts/{slug}）: 他人の下書きの slug と不存在 slug が同一応答、作者本人は 200")
        void 個人ブログslug詳細は不存在と同一応答() throws Exception {
            String slug = "oracle-personal-draft-" + key;
            em.persist(BlogPostEntity.builder()
                    .userId(authorId).authorId(authorId)
                    .title("個人の下書き " + slug).slug(slug).body("個人の下書き本文 " + slug)
                    .postType(PostType.BLOG).visibility(Visibility.PUBLIC).status(PostStatus.DRAFT)
                    .readingTimeMinutes((short) 1)
                    .build());
            em.flush();

            for (Long viewer : List.of(memberId, outsiderId)) {
                Outcome missing = outcome(mockMvc.perform(get("/api/v1/users/{userId}/blog/posts/{slug}",
                        authorId, "no-such-slug-" + key).with(user(viewer.toString()))).andReturn());
                Outcome actual = outcome(mockMvc.perform(get("/api/v1/users/{userId}/blog/posts/{slug}",
                        authorId, slug).with(user(viewer.toString()))).andReturn());
                assertSameAsMissing(missing, actual, "personal slug viewer=" + viewer);
                assertThat(actual.body()).doesNotContain("個人の下書き");
            }
            assertThat(mockMvc.perform(get("/api/v1/users/{userId}/blog/posts/{slug}", authorId, slug)
                    .with(user(authorId.toString()))).andReturn().getResponse().getStatus()).isEqualTo(200);
        }

        @Test
        @DisplayName("個人のPUBLISHED×PRIVATE記事は作者だけが読め、既存PUBLIC記事の非作者閲覧は維持される")
        void 個人の公開済PRIVATEは作者のみ閲覧でき既存PUBLICは維持される() throws Exception {
            String privateSlug = "personal-private-" + key;
            String existingPublicSlug = "personal-existing-public-" + key;
            em.persist(BlogPostEntity.builder()
                    .userId(authorId).authorId(authorId)
                    .title("個人PRIVATE " + privateSlug).slug(privateSlug).body("PRIVATE本文")
                    .postType(PostType.BLOG).visibility(Visibility.PRIVATE).status(PostStatus.PUBLISHED)
                    .readingTimeMinutes((short) 1)
                    .build());
            em.persist(BlogPostEntity.builder()
                    .userId(authorId).authorId(authorId)
                    .title("既存PUBLIC " + existingPublicSlug).slug(existingPublicSlug).body("PUBLIC本文")
                    .postType(PostType.BLOG).visibility(Visibility.PUBLIC).status(PostStatus.PUBLISHED)
                    .readingTimeMinutes((short) 1)
                    .build());
            em.flush();

            assertThat(mockMvc.perform(get("/api/v1/users/{userId}/blog/posts/{slug}", authorId, privateSlug)
                    .with(user(authorId.toString()))).andReturn().getResponse().getStatus()).isEqualTo(200);
            Outcome privateForOther = outcome(mockMvc.perform(get("/api/v1/users/{userId}/blog/posts/{slug}", authorId, privateSlug)
                    .with(user(outsiderId.toString()))).andReturn());
            assertThat(privateForOther).isEqualTo(new Outcome(404, "CMS_001"));
            assertThat(mockMvc.perform(get("/api/v1/users/{userId}/blog/posts/{slug}", authorId, existingPublicSlug)
                    .with(user(outsiderId.toString()))).andReturn().getResponse().getStatus()).isEqualTo(200);
        }

        private void assertSameAsMissing(Outcome missing, Outcome actual, String description) throws Exception {
            assertSameAsMissingWith(new Outcome(404, "CMS_001"), missing, actual, description);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-5 / AC-6: 他テナント・組織経路
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-5: 別組織配下（他テナント）のユーザーでも PUBLISHED×PUBLIC 記事のみが返り数えられる")
    void ac5_他テナントのユーザーも公開記事のみ() throws Exception {
        String visible = seedMatrix(teamId, null);
        em.flush();

        JsonNode body = okList(foreignId, "teamId", teamId.toString(), null, null);

        assertThat(body.path("meta").path("total").asLong()).isEqualTo(1);
        assertThat(slugs(body)).containsExactly(visible);
    }

    @Test
    @DisplayName("AC-6: organizationId 経路でも 非所属者=公開のみ・メンバー=MEMBERS_ONLY可・作者=自分のDRAFT可")
    void ac6_組織経路でも同じ() throws Exception {
        String visible = seedMatrix(null, orgId);
        String membersOnly = slugOf(Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
        String draft = slugOf(Visibility.PUBLIC, PostStatus.DRAFT);
        em.flush();

        // AC-1〜3 相当: 非所属者（slug 指定・数値指定の双方）
        for (String orgParam : List.of(orgId.toString(), orgSlug)) {
            JsonNode outsider = okList(outsiderId, "organizationId", orgParam, null, null);
            assertThat(outsider.path("meta").path("total").asLong()).as(orgParam).isEqualTo(1);
            assertThat(slugs(outsider)).as(orgParam).containsExactly(visible);
        }

        // AC-4a 相当: 組織メンバーには MEMBERS_ONLY が返り、他人の下書きは返らない
        Set<String> member = slugs(okList(memberId, "organizationId", orgId.toString(), null, null));
        assertThat(member).contains(visible, membersOnly).doesNotContain(draft);

        // AC-4b 相当: 作者本人には自分の DRAFT が返る
        Set<String> author = slugs(okList(authorId, "organizationId", orgId.toString(), null, null));
        assertThat(author).contains(visible, draft);
    }

    @Test
    @DisplayName("AC-6: organizationId 経路でも メンバー=MEMBERS_ONLY可・他人の下書き不可、作者=自分のDRAFT可 を件数（meta.total）まで検証する")
    void ac6_組織経路のメンバーと作者も件数まで同じ() throws Exception {
        String pub = orgPost(Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
        String membersOnly = orgPost(Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED).getSlug();
        String draft = orgPost(Visibility.PUBLIC, PostStatus.DRAFT).getSlug(); // 作者（authorId）の下書き
        em.flush();

        for (String orgParam : List.of(orgId.toString(), orgSlug)) {
            // AC-4a 相当: メンバーには PUBLIC と MEMBERS_ONLY の 2 件。作者の下書きは見えず数えない
            JsonNode member = okList(memberId, "organizationId", orgParam, null, null);
            assertThat(member.path("meta").path("total").asLong()).as("member " + orgParam).isEqualTo(2);
            assertThat(slugs(member)).as("member " + orgParam).containsExactlyInAnyOrder(pub, membersOnly);

            // AC-4b 相当: 作者（メンバーでもある）には自分の下書きを含む 3 件
            JsonNode author = okList(authorId, "organizationId", orgParam, null, null);
            assertThat(author.path("meta").path("total").asLong()).as("author " + orgParam).isEqualTo(3);
            assertThat(slugs(author)).as("author " + orgParam).containsExactlyInAnyOrder(pub, membersOnly, draft);

            // 対照: 非所属者には公開の 1 件のみ
            JsonNode outsider = okList(outsiderId, "organizationId", orgParam, null, null);
            assertThat(outsider.path("meta").path("total").asLong()).as("outsider " + orgParam).isEqualTo(1);
            assertThat(slugs(outsider)).as("outsider " + orgParam).containsExactly(pub);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-7: フォロワー・購入者（現行 Resolver どおり）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-7a: 非所属のフォロワーにも FOLLOWERS_ONLY は返らない（FollowBatchService の実装 Bean 不在のため現行 Resolver では誰にも不可視）")
    void ac7a_非所属フォロワーにもFOLLOWERS_ONLYは返らない() throws Exception {
        String visible = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
        String followersOnly = teamPost(Visibility.FOLLOWERS_ONLY, PostStatus.PUBLISHED).getSlug();
        em.persist(FollowEntity.builder()
                .followerType(FollowerType.USER).followerId(outsiderId)
                .followedType(FollowerType.USER).followedId(authorId)
                .build());
        em.flush();

        JsonNode body = okList(outsiderId, "teamId", teamId.toString(), null, null);

        assertThat(body.path("meta").path("total").asLong()).isEqualTo(1);
        assertThat(slugs(body)).containsExactly(visible).doesNotContain(followersOnly);
    }

    @Test
    @DisplayName("AC-7b: 課金条件を満たす非所属者には CUSTOM が返る（現行どおり）")
    void ac7b_購入済み非所属者にはCUSTOMが返る() throws Exception {
        BlogPostEntity custom = teamPost(Visibility.CUSTOM, PostStatus.PUBLISHED);
        PaymentItemEntity item = addGate(custom.getId(), teamId, null, false);
        pay(outsiderId, item);
        em.flush();

        JsonNode body = okList(outsiderId, "teamId", teamId.toString(), null, null);

        assertThat(body.path("meta").path("total").asLong()).isEqualTo(1);
        JsonNode node = bySlug(body, custom.getSlug());
        assertThat(node).as("購入済みの CUSTOM 記事").isNotNull();
        assertThat(node.path("accessState").asText()).isEqualTo("FULL");
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-8: スコープ可視性の門（一覧・詳細）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-8 スコープ可視性の門")
    class ScopeVisibilityGate {

        @ParameterizedTest(name = "team.visibility={0}")
        @ValueSource(strings = {"GUESTS_AND_ABOVE", "SUPPORTERS_AND_ABOVE", "MEMBERS_AND_ABOVE"})
        @DisplayName("AC-8: チーム可視性を満たさない閲覧者は 一覧でも詳細でも 記事が PUBLIC でも 不存在チームと同一応答")
        void ac8_チーム可視性を満たさない閲覧者は不存在と同一(String teamVisibility) throws Exception {
            String slug = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
            em.createNativeQuery("UPDATE teams SET visibility = :v WHERE id = :id")
                    .setParameter("v", teamVisibility).setParameter("id", teamId).executeUpdate();
            em.flush();
            em.clear();

            // 一覧（数値・slug の双方）: 不存在チームの現行応答 404 CMS_024 と同一
            Outcome missingList = outcome(list(outsiderId, "teamId", Long.toString(MISSING_ID)));
            for (String param : List.of(teamId.toString(), teamSlug)) {
                Outcome hidden = outcome(list(outsiderId, "teamId", param));
                assertThat(hidden).as("一覧 teamId=" + param).isEqualTo(new Outcome(404, "CMS_024"));
                assertThat(hidden).as("一覧 teamId=" + param).isEqualTo(missingList);
                assertThat(hidden.body()).doesNotContain(slug);
            }

            // 詳細: 不存在チームを数値で指定した詳細と同一応答
            Outcome missingDetail = outcome(detail(outsiderId, slug, "teamId", MISSING_ID));
            Outcome hiddenDetail = outcome(detail(outsiderId, slug, "teamId", teamId));
            assertThat(hiddenDetail).isEqualTo(new Outcome(404, "CMS_001"));
            assertThat(hiddenDetail).isEqualTo(missingDetail);
            assertThat(hiddenDetail.body()).doesNotContain("本文");
        }

        @Test
        @DisplayName("AC-8: 組織可視性（PRIVATE）を満たさない閲覧者は 一覧でも詳細でも 不存在組織と同一応答")
        void ac8_組織可視性を満たさない閲覧者は不存在と同一() throws Exception {
            String slug = orgPost(Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
            em.createNativeQuery("UPDATE organizations SET visibility = 'PRIVATE' WHERE id = :id")
                    .setParameter("id", orgId).executeUpdate();
            em.flush();
            em.clear();

            Outcome missingList = outcome(list(outsiderId, "organizationId", Long.toString(MISSING_ID)));
            for (String param : List.of(orgId.toString(), orgSlug)) {
                Outcome hidden = outcome(list(outsiderId, "organizationId", param));
                assertThat(hidden).as("一覧 organizationId=" + param).isEqualTo(new Outcome(404, "CMS_025"));
                assertThat(hidden).as("一覧 organizationId=" + param).isEqualTo(missingList);
                assertThat(hidden.body()).doesNotContain(slug);
            }

            Outcome missingDetail = outcome(detail(outsiderId, slug, "organizationId", MISSING_ID));
            Outcome hiddenDetail = outcome(detail(outsiderId, slug, "organizationId", orgId));
            assertThat(hiddenDetail).isEqualTo(new Outcome(404, "CMS_001"));
            assertThat(hiddenDetail).isEqualTo(missingDetail);
            assertThat(hiddenDetail.body()).doesNotContain("本文");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-9: 不存在／削除済み／PROVISIONED の応答一致
    // ═════════════════════════════════════════════════════════════════════

    enum ScopeState { MISSING, DELETED, PROVISIONED }

    static Stream<Arguments> ac9Cases() {
        List<Arguments> cases = new ArrayList<>();
        for (String scope : List.of("TEAM", "ORGANIZATION")) {
            for (ScopeState state : ScopeState.values()) {
                for (boolean bySlug : List.of(true, false)) {
                    cases.add(Arguments.of(scope, state, bySlug));
                }
            }
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "{0} {1} bySlug={2}")
    @MethodSource("ac9Cases")
    @DisplayName("AC-9: 不存在／削除済み／PROVISIONED のチーム・組織を slug・数値で指定した一覧の応答は全て一致（チーム 404 CMS_024 / 組織 404 CMS_025）")
    void ac9_一覧の存在秘匿応答は一致する(String scope, ScopeState state, boolean bySlug) throws Exception {
        boolean team = "TEAM".equals(scope);
        String param = team ? "teamId" : "organizationId";
        String value = scopeValueIn(team, state, bySlug);

        Outcome actual = outcome(list(outsiderId, param, value));

        assertThat(actual).isEqualTo(new Outcome(404, team ? "CMS_024" : "CMS_025"));
        assertThat(actual.body()).doesNotContain("ac9-");
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("ac9DetailCases")
    @DisplayName("AC-9: 削除済み／PROVISIONED のチーム・組織を数値で指定した詳細の応答は 不存在スコープの詳細と一致する（404 CMS_001）")
    void ac9_詳細の存在秘匿応答は一致する(String scope, ScopeState state) throws Exception {
        boolean team = "TEAM".equals(scope);
        String param = team ? "teamId" : "organizationId";
        String slug = "ac9-detail-" + key;
        Long scopeId = Long.valueOf(scopeValueIn(team, state, false, slug));

        Outcome missing = outcome(detail(outsiderId, slug, param, MISSING_ID));
        Outcome actual = outcome(detail(outsiderId, slug, param, scopeId));

        assertThat(actual).isEqualTo(new Outcome(404, "CMS_001"));
        assertThat(actual).isEqualTo(missing);
        assertThat(actual.body()).doesNotContain("本文");
    }

    static Stream<Arguments> ac9DetailCases() {
        return Stream.of(
                Arguments.of("TEAM", ScopeState.DELETED),
                Arguments.of("TEAM", ScopeState.PROVISIONED),
                Arguments.of("ORGANIZATION", ScopeState.DELETED),
                Arguments.of("ORGANIZATION", ScopeState.PROVISIONED));
    }

    /** 詳細の slug 経路で検査するスコープの状態（AC-9 の3状態＋閲覧不可）。 */
    enum DetailScopeState { MISSING, DELETED, PROVISIONED, INVISIBLE }

    static Stream<Arguments> ac9DetailSlugCases() {
        List<Arguments> cases = new ArrayList<>();
        for (String scope : List.of("TEAM", "ORGANIZATION")) {
            for (DetailScopeState state : DetailScopeState.values()) {
                cases.add(Arguments.of(scope, state));
            }
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("ac9DetailSlugCases")
    @DisplayName("AC-9: 詳細の teamId/organizationId に slug を渡しても 不存在／削除済み／PROVISIONED／閲覧不可は 不存在スコープを数値で指定した詳細と同一応答（404 CMS_001）")
    void ac9_詳細のslug経路も存在秘匿応答は一致する(String scope, DetailScopeState state) throws Exception {
        boolean team = "TEAM".equals(scope);
        String param = team ? "teamId" : "organizationId";
        String postSlug = "ac9-detail-slug-" + state.name().toLowerCase() + "-" + key;
        String value = state == DetailScopeState.INVISIBLE
                ? invisibleScopeSlug(team, postSlug)
                : scopeValueIn(team, ScopeState.valueOf(state.name()), true, postSlug);

        Outcome missing = outcome(detail(outsiderId, postSlug, param, MISSING_ID));
        Outcome actual = outcome(detail(outsiderId, postSlug, param, value));

        assertThat(actual).as(param + "=" + value).isEqualTo(new Outcome(404, "CMS_001"));
        assertThat(actual).as(param + "=" + value).isEqualTo(missing);
        assertThat(actual.body()).doesNotContain("本文").doesNotContain("AC-9 の記事");
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-20 / AC-21: スコープ未指定・個人経路で親スコープの門を迂回させない（Codex 2巡目）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-20: スコープ指定がすべて未指定・空白なら 404 CMS_001（不可視チームの公開記事も 見えるチームの公開記事も 読めない・previewToken 付きも同じ）")
    void ac20_スコープ未指定と空白は404() throws Exception {
        String hiddenSlug = "ac20-hidden-" + key;
        invisibleScopeSlug(true, hiddenSlug);
        BlogPostEntity visibleArticle = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
        em.flush();

        Outcome missing = outcome(detail(outsiderId, hiddenSlug, "teamId", MISSING_ID));
        assertThat(missing).isEqualTo(new Outcome(404, "CMS_001"));

        for (String slug : List.of(hiddenSlug, visibleArticle.getSlug())) {
            List<MockHttpServletRequestBuilder> requests = List.of(
                    get(DETAIL, slug),
                    get(DETAIL, slug).param("teamId", " "),
                    get(DETAIL, slug).param("teamId", ""),
                    get(DETAIL, slug).param("organizationId", " "),
                    get(DETAIL, slug).param("teamId", " ").param("organizationId", " "),
                    get(DETAIL, slug).param("userId", " "),
                    get(DETAIL, slug).param("userId", ""),
                    get(DETAIL, slug).param("teamId", " ").param("organizationId", " ").param("userId", " "),
                    get(DETAIL, slug).param("userId", " ").param("previewToken", "any-token"),
                    get(DETAIL, slug).param("previewToken", "any-token"),
                    get(DETAIL, slug).param("teamId", " ").param("previewToken", "any-token"));
            for (MockHttpServletRequestBuilder request : requests) {
                Outcome actual = outcome(mockMvc.perform(request.with(user(outsiderId.toString()))).andReturn());
                assertThat(actual).as(slug + " " + actual.body()).isEqualTo(missing);
                assertThat(actual.body()).doesNotContain("本文").doesNotContain("AC-9 の記事");
            }
        }
    }

    @Test
    @DisplayName("AC-21: userId 指定の個人経路にチーム記事の slug を渡しても 404 CMS_001（作者本人の userId でも・previewToken 付きでも）")
    void ac21_個人経路でチーム記事は読めない() throws Exception {
        String hiddenSlug = "ac21-hidden-" + key;
        invisibleScopeSlug(true, hiddenSlug);
        BlogPostEntity visibleArticle = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
        // user_id=作者 を併せ持つチーム記事・組織記事。userId 指定の検索（user_id 一致）には一致するため、
        // 「個人スコープ（team_id・organization_id とも null）か」の判定だけが拒否の根拠になる。
        // 本番の DDL には chk_bp_scope（team/org/user の XOR）があり作れない行だが、試験の DB は
        // ddl-auto=create で CHECK を持たないため作れる。判定を外した実装を落とすための検体として置く。
        String userAndTeamSlug = "ac21-user-team-" + key;
        String userAndOrgSlug = "ac21-user-org-" + key;
        for (String[] fixture : List.of(new String[] {"team", userAndTeamSlug}, new String[] {"org", userAndOrgSlug})) {
            boolean team = "team".equals(fixture[0]);
            em.persist(BlogPostEntity.builder()
                    .teamId(team ? teamId : null).organizationId(team ? null : orgId).userId(authorId)
                    .authorId(authorId).title("AC-9 の記事 " + fixture[1]).slug(fixture[1]).body("AC-9 の本文")
                    .postType(PostType.BLOG).visibility(Visibility.PUBLIC).status(PostStatus.PUBLISHED)
                    .readingTimeMinutes((short) 1)
                    .build());
        }
        em.flush();

        for (String slug : List.of(hiddenSlug, visibleArticle.getSlug(), userAndTeamSlug, userAndOrgSlug)) {
            for (Long viewer : List.of(outsiderId, authorId)) {
                Outcome byUserId = outcome(mockMvc.perform(get(DETAIL, slug).param("userId", authorId.toString())
                        .with(user(viewer.toString()))).andReturn());
                Outcome withPreview = outcome(mockMvc.perform(get(DETAIL, slug).param("userId", authorId.toString())
                        .param("previewToken", "any-token").with(user(viewer.toString()))).andReturn());
                Outcome personalPath = outcome(mockMvc.perform(
                        get("/api/v1/users/{userId}/blog/posts/{slug}", authorId, slug)
                                .with(user(viewer.toString()))).andReturn());
                for (Outcome actual : List.of(byUserId, withPreview, personalPath)) {
                    assertThat(actual).as(slug + " viewer=" + viewer).isEqualTo(new Outcome(404, "CMS_001"));
                    assertThat(actual.body()).doesNotContain("本文").doesNotContain("AC-9 の記事");
                }
            }
        }
    }

    @Test
    @DisplayName("AC-21 対照: 個人記事（team_id・organization_id とも null・user_id 一致）の正常な閲覧は 200（userId 指定・previewToken 付き・個人ブログの経路）")
    void ac21_個人記事の正常閲覧は200() throws Exception {
        String slug = "ac21-personal-" + key;
        em.persist(BlogPostEntity.builder()
                .userId(authorId).authorId(authorId)
                .title("個人記事 " + slug).slug(slug).body("個人の本文 " + slug)
                .postType(PostType.BLOG).visibility(Visibility.PUBLIC).status(PostStatus.PUBLISHED)
                .readingTimeMinutes((short) 1)
                .build());
        em.flush();

        List<MvcResult> results = List.of(
                mockMvc.perform(get(DETAIL, slug).param("userId", authorId.toString())
                        .with(user(outsiderId.toString()))).andReturn(),
                mockMvc.perform(get(DETAIL, slug).param("userId", authorId.toString()).param("previewToken", "any-token")
                        .with(user(outsiderId.toString()))).andReturn(),
                mockMvc.perform(get("/api/v1/users/{userId}/blog/posts/{slug}", authorId, slug)
                        .with(user(outsiderId.toString()))).andReturn());
        for (MvcResult result : results) {
            assertThat(result.getResponse().getStatus()).as(result.getRequest().getRequestURI()).isEqualTo(200);
            JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
            assertThat(data.path("content").path("slug").asText()).isEqualTo(slug);
        }

        // 別人の userId を指定しても他人の個人記事は引けない（user_id 一致が条件）
        Outcome otherUser = outcome(mockMvc.perform(get(DETAIL, slug).param("userId", memberId.toString())
                .with(user(outsiderId.toString()))).andReturn());
        assertThat(otherUser).isEqualTo(new Outcome(404, "CMS_001"));
    }

    @Test
    @DisplayName("AC-9 対照: 見えるチーム・組織の公開記事は、詳細を slug・数値のどちらで指定しても 200（組織の slug は組織として解決される）")
    void ac9_見えるスコープの公開記事は詳細が200() throws Exception {
        BlogPostEntity teamArticle = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
        BlogPostEntity orgArticle = orgPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
        em.flush();

        for (String value : List.of(teamId.toString(), teamSlug)) {
            MvcResult result = detail(outsiderId, teamArticle.getSlug(), "teamId", value);
            assertThat(result.getResponse().getStatus()).as("teamId=" + value).isEqualTo(200);
            JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
            assertThat(data.path("content").path("slug").asText()).isEqualTo(teamArticle.getSlug());
        }
        for (String value : List.of(orgId.toString(), orgSlug)) {
            MvcResult result = detail(outsiderId, orgArticle.getSlug(), "organizationId", value);
            assertThat(result.getResponse().getStatus()).as("organizationId=" + value).isEqualTo(200);
            JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
            assertThat(data.path("content").path("slug").asText()).isEqualTo(orgArticle.getSlug());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-10: 有料記事
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-10: 有料記事は 支払い済み=FULL／未払い・タイトル公開=LOCKED（本文・要約・カバーなし）／未払い・タイトル秘匿=一覧と件数から除外")
    void ac10_有料記事の一覧表示() throws Exception {
        BlogPostEntity paid = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
        BlogPostEntity locked = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
        BlogPostEntity titleHidden = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
        pay(outsiderId, addGate(paid.getId(), teamId, null, false));
        addGate(locked.getId(), teamId, null, false);
        addGate(titleHidden.getId(), teamId, null, true);
        em.flush();

        JsonNode body = okList(outsiderId, "teamId", teamId.toString(), null, null);

        assertThat(body.path("meta").path("total").asLong()).isEqualTo(2);
        assertThat(slugs(body)).containsExactlyInAnyOrder(paid.getSlug(), locked.getSlug());
        assertThat(body.toString()).doesNotContain(titleHidden.getSlug()).doesNotContain(titleHidden.getTitle());

        JsonNode full = bySlug(body, paid.getSlug());
        assertThat(full.path("accessState").asText()).isEqualTo("FULL");

        JsonNode lockedNode = bySlug(body, locked.getSlug());
        assertThat(lockedNode.path("accessState").asText()).isEqualTo("LOCKED");
        assertThat(lockedNode.path("content").path("title").asText()).isEqualTo(locked.getTitle());
        // マスクは各値を null にする（JSON に null として出うる）。欠落または null を許し、中身が返らないことを検証する。
        assertAbsentOrNull(lockedNode.path("content"), "body", "LOCKED は本文を返さない");
        assertAbsentOrNull(lockedNode.path("content"), "excerpt", "LOCKED は要約を返さない");
        assertAbsentOrNull(lockedNode.path("content"), "coverImageUrl", "LOCKED はカバーを返さない");
        assertThat(lockedNode.toString()).doesNotContain("本文 ").doesNotContain("要約 ").doesNotContain("example.com/cover/");
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-12: 空一覧
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-12a: 記事0件のチームは 200・空・total=0")
    void ac12a_記事0件は空() throws Exception {
        JsonNode body = okList(outsiderId, "teamId", teamId.toString(), null, null);

        assertThat(body.path("data").size()).isZero();
        assertThat(body.path("meta").path("total").asLong()).isZero();
    }

    @Test
    @DisplayName("AC-12b: 全記事が閲覧不可のチームは 200・空・total=0（件数で存在が漏れない）")
    void ac12b_全記事閲覧不可は空() throws Exception {
        teamPost(Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
        teamPost(Visibility.PRIVATE, PostStatus.PUBLISHED);
        teamPost(Visibility.PUBLIC, PostStatus.DRAFT);
        teamPost(Visibility.PUBLIC, PostStatus.ARCHIVED);
        em.flush();

        JsonNode body = okList(outsiderId, "teamId", teamId.toString(), null, null);

        assertThat(body.path("data").size()).isZero();
        assertThat(body.path("meta").path("total").asLong()).isZero();
        assertThat(body.path("meta").path("totalPages").asInt()).isZero();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-13: ページング
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-13: 非可視記事を飛ばした2ページ目・100件走査の境目（101件目）・最終ページの先（空）")
    void ac13_非可視を飛ばしたページ送り() throws Exception {
        // 130件を新しい順に並べ、10件ごとに1件を MEMBERS_ONLY（非所属者に不可視）にする → 可視 117 件。
        // サービスは 100 行単位で走査するため、可視の 101 件目（index 100）は 2 回目の走査に入る。
        List<String> visible = new ArrayList<>();
        List<Long> idsInOrder = new ArrayList<>();
        for (int i = 0; i < 130; i++) {
            boolean hidden = i % 10 == 9;
            BlogPostEntity post = teamPost(hidden ? Visibility.MEMBERS_ONLY : Visibility.PUBLIC,
                    PostStatus.PUBLISHED, String.format("ac13-%03d-%s", i, key));
            idsInOrder.add(post.getId());
            if (!hidden) {
                visible.add(post.getSlug());
            }
        }
        em.flush();
        // 並び順（pinned DESC, created_at DESC）を作成順で決定的にする。
        LocalDateTime base = LocalDateTime.of(2026, 1, 1, 0, 0);
        for (int i = 0; i < idsInOrder.size(); i++) {
            em.createNativeQuery("UPDATE blog_posts SET created_at = :at WHERE id = :id")
                    .setParameter("at", base.minusMinutes(i)).setParameter("id", idsInOrder.get(i))
                    .executeUpdate();
        }
        em.flush();
        em.clear();
        assertThat(visible).hasSize(117);

        JsonNode page0 = okList(outsiderId, "teamId", teamId.toString(), 0, 20);
        assertThat(page0.path("meta").path("total").asLong()).isEqualTo(117);
        assertThat(orderedSlugs(page0)).containsExactlyElementsOf(visible.subList(0, 20));

        JsonNode page1 = okList(outsiderId, "teamId", teamId.toString(), 1, 20);
        assertThat(orderedSlugs(page1)).as("非可視を飛ばした後の2ページ目")
                .containsExactlyElementsOf(visible.subList(20, 40));

        JsonNode page5 = okList(outsiderId, "teamId", teamId.toString(), 5, 20);
        assertThat(orderedSlugs(page5)).as("100件走査の境目をまたぐページ（可視101件目を含む）")
                .containsExactlyElementsOf(visible.subList(100, 117));

        JsonNode big = okList(outsiderId, "teamId", teamId.toString(), 1, 100);
        assertThat(orderedSlugs(big)).as("size=100 の2ページ目は可視101件目から")
                .containsExactlyElementsOf(visible.subList(100, 117));

        JsonNode beyond = okList(outsiderId, "teamId", teamId.toString(), 6, 20);
        assertThat(beyond.path("data").size()).as("最終ページの先は空").isZero();
        assertThat(beyond.path("meta").path("total").asLong()).isEqualTo(117);
    }

    /**
     * AC-13 size/page の範囲外。
     *
     * <p>根拠: 既存一覧 API は size 上限を {@code Math.min(size, 上限)} 等で丸める実装が約80ファイル、
     * {@code @Max} で 400 を返すのは 3 コントローラ（Billing/Recruitment/ReturnStay）のみのため、多数派の「丸め」
     * （size は 1〜100 へ、page 負値は 0 へ）に合わせる。ページ規則は閲覧者に依らないため、可視性の門と
     * 切り離してメンバーで検査する。</p>
     */
    @ParameterizedTest(name = "page={0} size={1}")
    @MethodSource("ac13SizeCases")
    @DisplayName("AC-13: size=0/1/100/101・page=-1 は 1〜100・page 0 へ丸めて 200")
    void ac13_範囲外のsizeとpageは丸める(int page, int size, int expectedSize, int expectedPage,
                                    int expectedCount) throws Exception {
        for (int i = 0; i < 3; i++) {
            teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
        }
        em.flush();

        JsonNode body = okList(memberId, "teamId", teamId.toString(), page, size);

        assertThat(body.path("meta").path("total").asLong()).isEqualTo(3);
        assertThat(body.path("meta").path("size").asInt()).isEqualTo(expectedSize);
        assertThat(body.path("meta").path("page").asInt()).isEqualTo(expectedPage);
        assertThat(body.path("data").size()).isEqualTo(expectedCount);
    }

    static Stream<Arguments> ac13SizeCases() {
        return Stream.of(
                Arguments.of(0, 0, 1, 0, 1),
                Arguments.of(0, 1, 1, 0, 1),
                Arguments.of(0, 100, 100, 0, 3),
                Arguments.of(0, 101, 100, 0, 3),
                Arguments.of(-1, 20, 20, 0, 3));
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-14: 未ログイン
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-14: 未ログインは一覧 401（現状維持）")
    void ac14_未ログインは401() throws Exception {
        teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
        orgPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
        em.flush();

        mockMvc.perform(get(LIST).param("teamId", teamId.toString()))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get(LIST).param("organizationId", orgId.toString()))
                .andExpect(status().isUnauthorized());
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-15: 書き込み系
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-15 書き込み系")
    class Writes {

        @Test
        @DisplayName("AC-15a: 非所属者の POST /api/v1/blog/posts（対象チーム・組織指定）は 403 で記事は増えない")
        void ac15a_非所属者の作成は拒否() throws Exception {
            long before = countPosts();

            for (Map.Entry<String, String> scope : Map.of("teamId", teamId.toString(),
                    "organizationId", orgId.toString()).entrySet()) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put(scope.getKey(), scope.getValue());
                body.put("title", "乗っ取り記事");
                body.put("body", "本文");
                body.put("visibility", "PUBLIC");
                mockMvc.perform(post(LIST).with(user(outsiderId.toString()))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(body)))
                        .andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.error.code").value("COMMON_002"));
            }
            assertThat(countPosts()).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-15b: 作者でも管理者でもない人（メンバー・非所属者）の PUT/DELETE は 403")
        void ac15b_非作者非管理者の更新削除は拒否() throws Exception {
            BlogPostEntity target = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
            em.flush();

            for (Long actor : List.of(memberId, outsiderId)) {
                mockMvc.perform(put(LIST + "/{id}", target.getId()).with(user(actor.toString()))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of("title", "改竄", "body", "改竄本文", "version", 1))))
                        .andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.error.code").value("COMMON_002"));
                mockMvc.perform(delete(LIST + "/{id}", target.getId()).with(user(actor.toString())))
                        .andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.error.code").value("COMMON_002"));
            }
            em.clear();
            Object deletedAt = em.createNativeQuery("SELECT deleted_at FROM blog_posts WHERE id = :id")
                    .setParameter("id", target.getId()).getSingleResult();
            assertThat(deletedAt).isNull();
        }

        @Test
        @DisplayName("AC-15c: 作者本人の PUT=200・DELETE=204 は維持")
        void ac15c_作者本人の更新削除は維持() throws Exception {
            BlogPostEntity target = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
            em.flush();

            mockMvc.perform(put(LIST + "/{id}", target.getId()).with(user(authorId.toString()))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("title", "作者の改題", "body", "作者の本文", "version", target.getVersion()))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.content.title").value("作者の改題"));
            mockMvc.perform(delete(LIST + "/{id}", target.getId()).with(user(authorId.toString())))
                    .andExpect(status().isNoContent());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // CMP-261125-2120: みたよ！（ID 指定経路）の存在オラクル — スコープ・有料ゲートも slug 詳細と同じ判定
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("CMP-261125-2120 みたよ！の ID 経路: スコープ不可視・titleHidden 未課金は不存在と同一応答")
    class ReactionIdRouteOracle {

        @Test
        @DisplayName("R1/R5: チーム可視性 MEMBERS_AND_ABOVE の PUBLIC 記事 — 非所属者・他テナント所属者の POST/DELETE は不存在 ID と同一、行数は不変。所属メンバーは 201")
        void r1_チーム可視性を満たさない者のみたよは不存在と同一() throws Exception {
            BlogPostEntity target = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
            em.flush();
            // DELETE の拒否も行数で確かめるため、非所属者が過去に付けた みたよ！ を置いておく。
            em.persist(BlogPostReactionEntity.builder().blogPostId(target.getId()).userId(outsiderId).build());
            setTeamVisibility(teamId, "MEMBERS_AND_ABOVE");

            for (Long viewer : List.of(outsiderId, foreignId)) {
                assertReactionHidden(viewer, target.getId(), "R1 team viewer=" + viewer);
            }
            assertThat(reactionStatus(post(LIST + "/{postId}/reactions", target.getId()), memberId))
                    .isEqualTo(201);
            assertThat(reactionStatus(delete(LIST + "/{postId}/reactions", target.getId()), memberId))
                    .isEqualTo(200);
        }

        @Test
        @DisplayName("R2/R5: 組織が PRIVATE の PUBLIC 記事 — 非所属者・他テナント所属者の POST/DELETE は不存在 ID と同一、所属メンバーは 201")
        void r2_組織可視性を満たさない者のみたよは不存在と同一() throws Exception {
            BlogPostEntity target = orgPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
            em.flush();
            em.persist(BlogPostReactionEntity.builder().blogPostId(target.getId()).userId(outsiderId).build());
            em.createNativeQuery("UPDATE organizations SET visibility = 'PRIVATE' WHERE id = :id")
                    .setParameter("id", orgId).executeUpdate();
            em.flush();
            em.clear();

            for (Long viewer : List.of(outsiderId, foreignId)) {
                assertReactionHidden(viewer, target.getId(), "R2 organization viewer=" + viewer);
            }
            assertThat(reactionStatus(post(LIST + "/{postId}/reactions", target.getId()), memberId))
                    .isEqualTo(201);
        }

        @ParameterizedTest(name = "team {0}")
        @ValueSource(strings = {"ARCHIVED", "DELETED", "PROVISIONED"})
        @DisplayName("R3/R5: チームがアーカイブ済み・論理削除済み・PROVISIONED（記事は未削除）なら 作者本人を含め POST/DELETE は不存在 ID と同一。ただしアーカイブ済みは SYSTEM_ADMIN のみ 201（DELETED・PROVISIONED は SYSTEM_ADMIN でも不存在と同一）")
        void r3_使えないチームの記事へのみたよは作者も不存在と同一(String state) throws Exception {
            BlogPostEntity target = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
            em.flush();
            em.persist(BlogPostReactionEntity.builder().blogPostId(target.getId()).userId(authorId).build());
            em.persist(BlogPostReactionEntity.builder().blogPostId(target.getId()).userId(outsiderId).build());
            Long systemAdminId = saveUser("sysadmin-r3-" + state);
            MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
            String update = switch (state) {
                case "ARCHIVED" -> "UPDATE teams SET archived_at = NOW() WHERE id = :id";
                case "DELETED" -> "UPDATE teams SET deleted_at = NOW() WHERE id = :id";
                default -> "UPDATE teams SET lifecycle_status = 'PROVISIONED' WHERE id = :id";
            };
            em.createNativeQuery(update).setParameter("id", teamId).executeUpdate();
            em.flush();
            em.clear();

            for (Long viewer : List.of(authorId, memberId, outsiderId)) {
                assertReactionHidden(viewer, target.getId(), "R3 team " + state + " viewer=" + viewer);
            }
            // docs（F06.1・security/01 §3.3.2）: アーカイブ済みは SYSTEM_ADMIN のみ。削除済み・PROVISIONED は SYSTEM_ADMIN でも不在と同一。
            if ("ARCHIVED".equals(state)) {
                assertThat(reactionStatus(post(LIST + "/{postId}/reactions", target.getId()), systemAdminId))
                        .as("R3 team ARCHIVED SYSTEM_ADMIN").isEqualTo(201);
            } else {
                assertReactionHidden(systemAdminId, target.getId(), "R3 team " + state + " SYSTEM_ADMIN");
            }
        }

        @Test
        @DisplayName("R4/R5: titleHidden の有料ゲートで未課金なら POST/DELETE は不存在 ID と同一。課金済みは 201、titleHidden=false でロック中は 201（現状維持）、SYSTEM_ADMIN は 201")
        void r4_タイトル秘匿の未課金記事へのみたよは不存在と同一() throws Exception {
            BlogPostEntity hidden = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
            BlogPostEntity paidHidden = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
            BlogPostEntity locked = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
            em.flush();
            addGate(hidden.getId(), teamId, null, true);
            pay(outsiderId, addGate(paidHidden.getId(), teamId, null, true));
            addGate(locked.getId(), teamId, null, false);
            em.persist(BlogPostReactionEntity.builder().blogPostId(hidden.getId()).userId(outsiderId).build());
            Long systemAdminId = saveUser("sysadmin-r4");
            MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
            em.flush();
            em.clear();

            assertReactionHidden(outsiderId, hidden.getId(), "R4 titleHidden unpaid");
            assertThat(reactionStatus(post(LIST + "/{postId}/reactions", paidHidden.getId()), outsiderId))
                    .as("R4 titleHidden paid").isEqualTo(201);
            assertThat(reactionStatus(post(LIST + "/{postId}/reactions", locked.getId()), outsiderId))
                    .as("R4 titleHidden=false locked").isEqualTo(201);
            assertThat(reactionStatus(post(LIST + "/{postId}/reactions", hidden.getId()), systemAdminId))
                    .as("R4 SYSTEM_ADMIN").isEqualTo(201);
        }

        @Test
        @DisplayName("ロール横断（チーム可視性 MEMBERS_AND_ABOVE の PUBLIC 記事）: 未ログインは不存在 ID と同一の未認証応答／非所属・他テナントは 404 CMS_001／MEMBER・作者・スコープ ADMIN・SYSTEM_ADMIN は 201")
        void ロール横断の許可拒否表() throws Exception {
            BlogPostEntity target = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
            Long scopeAdminId = saveUser("scope-admin-rt");
            MembershipTestHelper.insertMembership(em, scopeAdminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, scopeAdminId, "ADMIN", teamId, null);
            Long systemAdminId = saveUser("sysadmin-rt");
            MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
            em.flush();
            setTeamVisibility(teamId, "MEMBERS_AND_ABOVE");

            // 未ログイン: 実在 ID と不存在 ID の応答が同一（認証の門で止まり、記事の有無を漏らさない）
            Outcome anonymousMissing = outcome(mockMvc.perform(post(LIST + "/{postId}/reactions", MISSING_ID))
                    .andReturn());
            Outcome anonymousActual = outcome(mockMvc.perform(post(LIST + "/{postId}/reactions", target.getId()))
                    .andReturn());
            assertThat(anonymousActual.status()).as("未ログイン").isIn(401, 403);
            assertThat(anonymousActual).as("未ログイン").isEqualTo(anonymousMissing);

            for (Long viewer : List.of(outsiderId, foreignId)) {
                assertReactionHidden(viewer, target.getId(), "role table viewer=" + viewer);
            }
            Map<String, Long> allowed = new LinkedHashMap<>();
            allowed.put("MEMBER", memberId);
            allowed.put("作者", authorId);
            allowed.put("スコープ ADMIN", scopeAdminId);
            allowed.put("SYSTEM_ADMIN", systemAdminId);
            for (Map.Entry<String, Long> e : allowed.entrySet()) {
                assertThat(reactionStatus(post(LIST + "/{postId}/reactions", target.getId()), e.getValue()))
                        .as("role table " + e.getKey()).isEqualTo(201);
            }
        }

        /** POST・DELETE の双方が 同じ閲覧者の不存在 ID と同一応答（404 CMS_001・同一メッセージ）で、行数が変わらないこと。 */
        private void assertReactionHidden(Long viewer, Long postId, String description) throws Exception {
            long before = countReactions(postId);
            for (String method : List.of("POST", "DELETE")) {
                Outcome missing = outcome(mockMvc.perform(reactionRequest(method, MISSING_ID)
                        .with(user(viewer.toString()))).andReturn());
                Outcome actual = outcome(mockMvc.perform(reactionRequest(method, postId)
                        .with(user(viewer.toString()))).andReturn());
                assertSameAsMissingWith(new Outcome(404, "CMS_001"), missing, actual, description + " " + method);
            }
            assertThat(countReactions(postId)).as(description + " 行数").isEqualTo(before);
        }

        private MockHttpServletRequestBuilder reactionRequest(String method, Long postId) {
            return "POST".equals(method)
                    ? post(LIST + "/{postId}/reactions", postId)
                    : delete(LIST + "/{postId}/reactions", postId);
        }

        private int reactionStatus(MockHttpServletRequestBuilder request, Long viewer) throws Exception {
            return mockMvc.perform(request.with(user(viewer.toString()))).andReturn().getResponse().getStatus();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // CMP-261125-2120（公開コメント側の兄弟行）: 公開コメントの ID 経路は 公開ページの記事詳細と同じ判定
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("公開コメント /api/v1/public/blog-posts/{postId}/comments: 公開ページの記事詳細で見えない記事は不存在と同一応答（404 PUBLIC_008）")
    class PublicCommentIdRouteOracle {

        private static final String COMMENTS = "/api/v1/public/blog-posts/{postId}/comments";

        @Test
        @DisplayName("C1/C5: 論理削除・下書き・予約公開中・PUBLIC 以外・public_visible=false は GET/POST とも不存在 ID と同一（既存挙動の固定）、コメント行は増えない")
        void c1_記事自体が公開でなければ不存在と同一() throws Exception {
            Map<String, Long> cases = new LinkedHashMap<>();
            BlogPostEntity deleted = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
            cases.put("論理削除", deleted.getId());
            cases.put("下書き", teamPost(Visibility.PUBLIC, PostStatus.DRAFT).getId());
            // 予約公開中は status=DRAFT のまま published_at に未来時刻を持つ（BlogScheduledPublishBatchService）。
            BlogPostEntity scheduled = teamPost(Visibility.PUBLIC, PostStatus.DRAFT);
            cases.put("予約公開中", scheduled.getId());
            cases.put("PUBLIC 以外", teamPost(Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED).getId());
            BlogPostEntity hiddenFromPublic = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
            hiddenFromPublic.updatePublicVisible(false);
            cases.put("public_visible=false", hiddenFromPublic.getId());
            em.flush();
            em.createNativeQuery("UPDATE blog_posts SET deleted_at = NOW() WHERE id = :id")
                    .setParameter("id", deleted.getId()).executeUpdate();
            em.createNativeQuery("UPDATE blog_posts SET published_at = :at WHERE id = :id")
                    .setParameter("at", LocalDateTime.now().plusDays(3))
                    .setParameter("id", scheduled.getId()).executeUpdate();
            em.flush();
            em.clear();

            for (Map.Entry<String, Long> e : cases.entrySet()) {
                assertCommentHidden(e.getValue(), List.of(outsiderId), "C1 " + e.getKey());
            }
        }

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.cms.BlogPostListScopeVisibilityIT#commentScopeCases")
        @DisplayName("C2/C5: チーム・組織が 非公開・アーカイブ・論理削除・PROVISIONED なら 記事が公開でも GET/POST とも不存在 ID と同一、コメント行は増えない")
        void c2_スコープが公開でなければ不存在と同一(String scope, String state) throws Exception {
            boolean team = "TEAM".equals(scope);
            BlogPostEntity target = team
                    ? teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED)
                    : orgPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
            em.flush();
            String table = team ? "teams" : "organizations";
            String update = switch (state) {
                case "NOT_PUBLIC" -> "UPDATE " + table + " SET visibility = '"
                        + (team ? "MEMBERS_AND_ABOVE" : "PRIVATE") + "' WHERE id = :id";
                case "ARCHIVED" -> "UPDATE " + table + " SET archived_at = NOW() WHERE id = :id";
                case "DELETED" -> "UPDATE " + table + " SET deleted_at = NOW() WHERE id = :id";
                default -> "UPDATE " + table + " SET lifecycle_status = 'PROVISIONED' WHERE id = :id";
            };
            em.createNativeQuery(update).setParameter("id", team ? teamId : orgId).executeUpdate();
            em.flush();
            em.clear();

            assertCommentHidden(target.getId(), List.of(outsiderId, memberId, authorId),
                    "C2 " + scope + " " + state);
        }

        @Test
        @DisplayName("C3/C5: titleHidden の有料ゲートで未課金なら GET/POST とも不存在 ID と同一。課金済みは 200/201、titleHidden=false は 200/201（現状維持）")
        void c3_タイトル秘匿の未課金記事は不存在と同一() throws Exception {
            BlogPostEntity hidden = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
            BlogPostEntity locked = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
            em.flush();
            PaymentItemEntity hiddenItem = addGate(hidden.getId(), teamId, null, true);
            addGate(locked.getId(), teamId, null, false);
            pay(memberId, hiddenItem);
            em.flush();
            em.clear();

            // 未ログイン（GET のみ）と未課金のログイン者は不存在と同一
            assertCommentHidden(hidden.getId(), List.of(outsiderId), "C3 titleHidden unpaid");
            // 課金済みの閲覧者には見える
            assertThat(commentGet(hidden.getId(), memberId).status()).as("C3 paid GET").isEqualTo(200);
            assertThat(commentPost(hidden.getId(), memberId).status()).as("C3 paid POST").isEqualTo(201);
            // titleHidden=false のロック中記事は公開ページでもタイトルを出すので、コメントも従来どおり
            assertThat(commentGet(locked.getId(), null).status()).as("C3 locked GET").isEqualTo(200);
            assertThat(commentPost(locked.getId(), outsiderId).status()).as("C3 locked POST").isEqualTo(201);
        }

        @Test
        @DisplayName("C4/C5: 個人記事（チームも組織も持たない）は 公開状態でも GET/POST とも不存在 ID と同一、コメント行は増えない")
        void c4_個人記事は不存在と同一() throws Exception {
            BlogPostEntity personal = BlogPostEntity.builder()
                    .userId(authorId).authorId(authorId)
                    .title("個人の公開記事").slug("c4-personal-" + key).body("個人の公開本文")
                    .postType(PostType.BLOG).visibility(Visibility.PUBLIC).status(PostStatus.PUBLISHED)
                    .readingTimeMinutes((short) 1)
                    .build();
            em.persist(personal);
            em.flush();
            em.clear();

            assertCommentHidden(personal.getId(), List.of(outsiderId, authorId), "C4 personal");
        }

        @Test
        @DisplayName("C6: 公開チーム・公開組織の公開記事は GET 200・POST 201（コメント行が1件増える）")
        void c6_正常な公開記事は読めて書ける() throws Exception {
            BlogPostEntity teamTarget = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
            BlogPostEntity orgTarget = orgPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
            em.flush();
            em.clear();

            for (BlogPostEntity target : List.of(teamTarget, orgTarget)) {
                assertThat(commentGet(target.getId(), null).status()).as("C6 anonymous GET").isEqualTo(200);
                long before = countComments(target.getId());
                assertThat(commentPost(target.getId(), outsiderId).status()).as("C6 POST").isEqualTo(201);
                assertThat(countComments(target.getId())).as("C6 行数").isEqualTo(before + 1);
            }
        }

        @Test
        @DisplayName("ロール横断: 非公開チームの公開記事は 未ログイン・非所属・他テナント・MEMBER・作者・スコープ ADMIN・SYSTEM_ADMIN のすべてで不存在と同一。公開チームの記事は全員 GET 200・ログイン者は POST 201")
        void ロール横断の許可拒否表() throws Exception {
            Long scopeAdminId = saveUser("scope-admin-c");
            MembershipTestHelper.insertMembership(em, scopeAdminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, scopeAdminId, "ADMIN", teamId, null);
            Long systemAdminId = saveUser("sysadmin-c");
            MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
            String privateTeamSlug = "c-private-team-" + key;
            Long privateTeamId = TeamOrgFixtureHelper.insertTeam(em, "非公開チーム", privateTeamSlug);
            for (Long user : List.of(authorId, memberId, scopeAdminId)) {
                MembershipTestHelper.insertMembership(em, user, ScopeType.TEAM, privateTeamId, RoleKind.MEMBER);
            }
            MembershipTestHelper.insertUserRole(em, scopeAdminId, "ADMIN", privateTeamId, null);
            BlogPostEntity hidden = savePost(privateTeamId, null, Visibility.PUBLIC, PostStatus.PUBLISHED,
                    "c-role-hidden-" + key);
            BlogPostEntity open = teamPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
            em.flush();
            setTeamVisibility(privateTeamId, "MEMBERS_AND_ABOVE");

            List<Long> everyone = List.of(outsiderId, foreignId, memberId, authorId, scopeAdminId, systemAdminId);
            assertCommentHidden(hidden.getId(), everyone, "role table hidden");

            assertThat(commentGet(open.getId(), null).status()).as("role table open anonymous").isEqualTo(200);
            for (Long viewer : everyone) {
                assertThat(commentGet(open.getId(), viewer).status()).as("role table open GET " + viewer)
                        .isEqualTo(200);
                assertThat(commentPost(open.getId(), viewer).status()).as("role table open POST " + viewer)
                        .isEqualTo(201);
            }
        }

        /**
         * 未ログインの GET と、各ログイン者の GET・POST が すべて同じ条件の不存在 ID と同一応答
         * （404 PUBLIC_008・同一メッセージ）で、コメント行が増えないこと。
         */
        private void assertCommentHidden(Long postId, List<Long> viewers, String description) throws Exception {
            long before = countComments(postId);
            assertSameAsMissingWith(new Outcome(404, "PUBLIC_008"), commentGet(MISSING_ID, null),
                    commentGet(postId, null), description + " anonymous GET");
            for (Long viewer : viewers) {
                assertSameAsMissingWith(new Outcome(404, "PUBLIC_008"), commentGet(MISSING_ID, viewer),
                        commentGet(postId, viewer), description + " GET viewer=" + viewer);
                assertSameAsMissingWith(new Outcome(404, "PUBLIC_008"), commentPost(MISSING_ID, viewer),
                        commentPost(postId, viewer), description + " POST viewer=" + viewer);
            }
            assertThat(countComments(postId)).as(description + " 行数").isEqualTo(before);
        }

        private Outcome commentGet(Long postId, Long viewer) throws Exception {
            MockHttpServletRequestBuilder request = get(COMMENTS, postId);
            if (viewer != null) {
                request.with(user(viewer.toString()));
            }
            return outcome(mockMvc.perform(request).andReturn());
        }

        private Outcome commentPost(Long postId, Long viewer) throws Exception {
            return outcome(mockMvc.perform(post(COMMENTS, postId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"content\":\"コメント " + key + "\"}")
                    .with(user(viewer.toString()))).andReturn());
        }
    }

    @Nested
    @DisplayName("ALIC-1 公開ページの記事一覧 /api/v1/public/(teams|organizations)/{id}/posts: titleHidden の有料記事は 公開詳細で見えない閲覧者には一覧にも出さず、件数にも数えない")
    class PublicListPaywall {

        private static final String TEAM_LIST = "/api/v1/public/teams/{teamId}/posts";
        private static final String ORG_LIST = "/api/v1/public/organizations/{slug}/posts";

        @Test
        @DisplayName("L1/L3: チームの公開一覧。未ログイン・非所属・未課金メンバー・他テナントには titleHidden 未課金記事の ID もタイトルも出ず、件数は除外後。titleHidden=false のロック中記事は出る（現状維持）")
        void l1_チーム公開一覧は未課金にタイトル秘匿記事を出さない() throws Exception {
            Fixture f = seed(teamId, null);
            for (Long viewer : java.util.Arrays.asList(null, outsiderId, memberId, foreignId)) {
                assertListExcludesHidden(TEAM_LIST, teamId, viewer, f, "L1 team viewer=" + viewer);
            }
        }

        @Test
        @DisplayName("L1/L3: 組織の公開一覧も同じ")
        void l1_組織公開一覧も同じ() throws Exception {
            Fixture f = seed(null, orgId);
            for (Long viewer : java.util.Arrays.asList(null, outsiderId, memberId, foreignId)) {
                assertListExcludesHidden(ORG_LIST, orgSlug, viewer, f, "L1 org viewer=" + viewer);
            }
        }

        @Test
        @DisplayName("L2: 課金済みの閲覧者と SYSTEM_ADMIN には titleHidden 記事も出る（公開詳細と同じ範囲）。件数も含めて数える")
        void l2_課金済みとシステム管理者には出る() throws Exception {
            Fixture team = seed(teamId, null);
            Fixture org = seed(null, orgId);
            Long systemAdminId = saveUser("sysadmin-l2");
            MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
            em.flush();
            em.clear();

            for (Long viewer : List.of(team.payerId(), systemAdminId)) {
                JsonNode body = publicList(TEAM_LIST, teamId, viewer, 0, 20);
                assertThat(sourceIds(body)).as("L2 team viewer=" + viewer)
                        .containsExactlyInAnyOrder(team.openId(), team.lockedId(), team.hiddenId());
                assertThat(body.path("totalElements").asLong()).as("L2 team total viewer=" + viewer).isEqualTo(3);
                // 公開詳細も同じ範囲で 200
                assertThat(mockMvc.perform(get(TEAM_LIST + "/{postId}", teamId, team.hiddenId())
                        .with(user(viewer.toString()))).andReturn().getResponse().getStatus())
                        .as("L2 team detail viewer=" + viewer).isEqualTo(200);
            }
            for (Long viewer : List.of(org.payerId(), systemAdminId)) {
                JsonNode body = publicList(ORG_LIST, orgSlug, viewer, 0, 20);
                assertThat(sourceIds(body)).as("L2 org viewer=" + viewer)
                        .containsExactlyInAnyOrder(org.openId(), org.lockedId(), org.hiddenId());
                assertThat(body.path("totalElements").asLong()).as("L2 org total viewer=" + viewer).isEqualTo(3);
            }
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
            Outcome detail = outcome(mockMvc.perform(withViewer(get(path + "/{postId}", scope, f.hiddenId()), viewer))
                    .andReturn());
            assertThat(detail).as(description + " detail").isEqualTo(new Outcome(404, "PUBLIC_003"));
        }

        /** 公開記事（ゲートなし）・titleHidden ゲート付き（payer だけ課金済み）・titleHidden=false のロック中 を1件ずつ作る。 */
        private Fixture seed(Long team, Long org) {
            BlogPostEntity open = savePost(team, org, Visibility.PUBLIC, PostStatus.PUBLISHED, "l-open-" + UUID.randomUUID());
            BlogPostEntity hidden = savePost(team, org, Visibility.PUBLIC, PostStatus.PUBLISHED, "l-hidden-" + UUID.randomUUID());
            BlogPostEntity locked = savePost(team, org, Visibility.PUBLIC, PostStatus.PUBLISHED, "l-locked-" + UUID.randomUUID());
            em.flush();
            Long payerId = saveUser("payer-l-" + UUID.randomUUID().toString().substring(0, 6));
            pay(payerId, addGate(hidden.getId(), team, org, true));
            addGate(locked.getId(), team, org, false);
            em.flush();
            em.clear();
            return new Fixture(open.getId(), hidden.getId(), hidden.getTitle(), locked.getId(), payerId);
        }

        private JsonNode publicList(String path, Object scope, Long viewer, int page, int size) throws Exception {
            String body = mockMvc.perform(withViewer(get(path, scope)
                            .param("page", Integer.toString(page)).param("size", Integer.toString(size)), viewer))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            return objectMapper.readTree(body);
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
    }

    record Fixture(Long openId, Long hiddenId, String hiddenTitle, Long lockedId, Long payerId) {
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    record Outcome(int status, String code, String body) {
        Outcome(int status, String code) {
            this(status, code, null);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Outcome other && status == other.status
                    && java.util.Objects.equals(code, other.code);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(status, code);
        }

        @Override
        public String toString() {
            return status + " " + code;
        }
    }

    /**
     * 拒否応答が 同じ条件の不存在 ID の応答と status・error.code・error.message まで一致すること
     * （docs/security/01 §3.3.2）。{@code expected} は不存在 ID の応答として期待する status・code。
     */
    private void assertSameAsMissingWith(Outcome expected, Outcome missing, Outcome actual, String description)
            throws Exception {
        assertThat(missing).as(description + " (missing)").isEqualTo(expected);
        String missingMessage = objectMapper.readTree(missing.body()).path("error").path("message").asText();
        assertThat(missingMessage).as(description + " (missing message)").isNotBlank();
        assertThat(actual).as(description).isEqualTo(missing);
        assertThat(objectMapper.readTree(actual.body()).path("error").path("message").asText())
                .as(description + " message").isEqualTo(missingMessage);
    }

    static Stream<Arguments> commentScopeCases() {
        List<Arguments> cases = new ArrayList<>();
        for (String scope : List.of("TEAM", "ORGANIZATION")) {
            for (String state : List.of("NOT_PUBLIC", "ARCHIVED", "DELETED", "PROVISIONED")) {
                cases.add(Arguments.of(scope, state));
            }
        }
        return cases.stream();
    }

    private void setTeamVisibility(Long team, String visibility) {
        em.createNativeQuery("UPDATE teams SET visibility = :v WHERE id = :id")
                .setParameter("v", visibility).setParameter("id", team).executeUpdate();
        em.flush();
        em.clear();
    }

    private long countReactions(Long postId) {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM blog_post_reactions WHERE blog_post_id = :id")
                .setParameter("id", postId).getSingleResult()).longValue();
    }

    private long countComments(Long postId) {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM public_post_comments WHERE post_id = :id")
                .setParameter("id", postId).getSingleResult()).longValue();
    }

    private Outcome outcome(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString();
        String code = null;
        if (!body.isBlank()) {
            JsonNode node = objectMapper.readTree(body).path("error").path("code");
            code = node.isMissingNode() || node.isNull() ? null : node.asText();
        }
        return new Outcome(result.getResponse().getStatus(), code, body);
    }

    private MvcResult list(Long viewer, String param, String value) throws Exception {
        return mockMvc.perform(get(LIST).param(param, value).with(user(viewer.toString()))).andReturn();
    }

    private MvcResult detail(Long viewer, String slug, String param, Long scopeId) throws Exception {
        return detail(viewer, slug, param, scopeId.toString());
    }

    private MvcResult detail(Long viewer, String slug, String param, String scopeValue) throws Exception {
        return mockMvc.perform(get(DETAIL, slug).param(param, scopeValue)
                .with(user(viewer.toString()))).andReturn();
    }

    /**
     * 非所属者からは見えない（チーム: MEMBERS_AND_ABOVE、組織: PRIVATE）実在スコープに PUBLIC×PUBLISHED 記事を置き、
     * スコープの slug を返す。
     */
    private String invisibleScopeSlug(boolean team, String postSlug) {
        String scopeSlug = "ac9-scope-invisible-" + key;
        Long scopeId = team
                ? TeamOrgFixtureHelper.insertTeam(em, "AC-9 不可視チーム", scopeSlug)
                : TeamOrgFixtureHelper.insertOrganization(em, "AC-9 不可視組織", scopeSlug);
        em.persist(BlogPostEntity.builder()
                .teamId(team ? scopeId : null).organizationId(team ? null : scopeId)
                .authorId(authorId).title("AC-9 の記事").slug(postSlug).body("AC-9 の本文")
                .visibility(Visibility.PUBLIC).status(PostStatus.PUBLISHED).postType(PostType.BLOG)
                .build());
        em.flush();
        String update = team
                ? "UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id"
                : "UPDATE organizations SET visibility = 'PRIVATE' WHERE id = :id";
        em.createNativeQuery(update).setParameter("id", scopeId).executeUpdate();
        em.flush();
        em.clear();
        return scopeSlug;
    }

    private JsonNode okList(Long viewer, String param, String value, Integer page, Integer size) throws Exception {
        MockHttpServletRequestBuilder request = get(LIST).param(param, value).with(user(viewer.toString()));
        if (page != null) {
            request.param("page", page.toString());
        }
        if (size != null) {
            request.param("size", size.toString());
        }
        String body = mockMvc.perform(request)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body);
    }

    /** フィールドが欠落しているか JSON null であること（値が入っていないこと）を検証する。 */
    private static void assertAbsentOrNull(JsonNode node, String field, String description) {
        JsonNode value = node.get(field);
        assertThat(value == null || value.isNull()).as(description + " (" + field + "=" + value + ")").isTrue();
    }

    private static Set<String> slugs(JsonNode body) {
        return new LinkedHashSet<>(orderedSlugs(body));
    }

    private static List<String> orderedSlugs(JsonNode body) {
        List<String> slugs = new ArrayList<>();
        for (JsonNode item : body.path("data")) {
            slugs.add(item.path("content").path("slug").asText());
        }
        return slugs;
    }

    private static JsonNode bySlug(JsonNode body, String slug) {
        for (JsonNode item : body.path("data")) {
            if (slug.equals(item.path("content").path("slug").asText())) {
                return item;
            }
        }
        return null;
    }

    /** 状態ごとの不存在／削除済み／PROVISIONED スコープを用意し、指定方法（slug か数値）の値を返す。 */
    private String scopeValueIn(boolean team, ScopeState state, boolean bySlug) {
        return scopeValueIn(team, state, bySlug, "ac9-" + state.name().toLowerCase() + "-" + key);
    }

    private String scopeValueIn(boolean team, ScopeState state, boolean bySlug, String postSlug) {
        if (state == ScopeState.MISSING) {
            return bySlug ? "no-such-scope-" + key : Long.toString(MISSING_ID);
        }
        String scopeSlug = "ac9-scope-" + state.name().toLowerCase() + "-" + key;
        Long scopeId = team
                ? TeamOrgFixtureHelper.insertTeam(em, "AC-9 チーム", scopeSlug)
                : TeamOrgFixtureHelper.insertOrganization(em, "AC-9 組織", scopeSlug);
        // スコープ内には PUBLIC×PUBLISHED 記事を置き、応答から存在が漏れないかを見る。
        em.persist(BlogPostEntity.builder()
                .teamId(team ? scopeId : null).organizationId(team ? null : scopeId)
                .authorId(authorId).title("AC-9 の記事").slug(postSlug).body("AC-9 の本文")
                .visibility(Visibility.PUBLIC).status(PostStatus.PUBLISHED).postType(PostType.BLOG)
                .build());
        em.flush();
        String table = team ? "teams" : "organizations";
        String update = state == ScopeState.DELETED
                ? "UPDATE " + table + " SET deleted_at = NOW() WHERE id = :id"
                : "UPDATE " + table + " SET lifecycle_status = 'PROVISIONED' WHERE id = :id";
        em.createNativeQuery(update).setParameter("id", scopeId).executeUpdate();
        em.flush();
        em.clear();
        return bySlug ? scopeSlug : scopeId.toString();
    }

    /**
     * 全公開範囲（PUBLISHED）と PUBLISHED 以外の全状態（PUBLIC）の記事を1件ずつ作り、
     * 非所属者に見えるべき唯一の slug（PUBLIC×PUBLISHED）を返す。CUSTOM には未払いゲートを付ける。
     */
    private String seedMatrix(Long team, Long org) {
        String visible = null;
        for (Visibility visibility : Visibility.values()) {
            BlogPostEntity post = savePost(team, org, visibility, PostStatus.PUBLISHED,
                    slugOf(visibility, PostStatus.PUBLISHED));
            if (visibility == Visibility.PUBLIC) {
                visible = post.getSlug();
            }
            if (visibility == Visibility.CUSTOM) {
                addGate(post.getId(), team, org, false);
            }
        }
        for (PostStatus status : PostStatus.values()) {
            if (status != PostStatus.PUBLISHED) {
                savePost(team, org, Visibility.PUBLIC, status, slugOf(Visibility.PUBLIC, status));
            }
        }
        return visible;
    }

    private String slugOf(Visibility visibility, PostStatus status) {
        return ("m-" + visibility.name() + "-" + status.name() + "-" + key).toLowerCase().replace('_', '-');
    }

    private BlogPostEntity teamPost(Visibility visibility, PostStatus status) {
        return teamPost(visibility, status, "p-" + UUID.randomUUID());
    }

    private BlogPostEntity teamPost(Visibility visibility, PostStatus status, String slug) {
        return savePost(teamId, null, visibility, status, slug);
    }

    private BlogPostEntity orgPost(Visibility visibility, PostStatus status) {
        return savePost(null, orgId, visibility, status, "p-" + UUID.randomUUID());
    }

    private BlogPostEntity savePost(Long team, Long org, Visibility visibility, PostStatus status, String slug) {
        BlogPostEntity post = BlogPostEntity.builder()
                .teamId(team).organizationId(org).authorId(authorId)
                .title("記事 " + slug).slug(slug).body("本文 " + slug)
                .excerpt("要約 " + slug).coverImageUrl("https://example.com/cover/" + slug + ".png")
                .postType(PostType.BLOG).visibility(visibility).status(status)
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

    private long countPosts() {
        return ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM blog_posts WHERE team_id = :t OR organization_id = :o")
                .setParameter("t", teamId).setParameter("o", orgId).getSingleResult()).longValue();
    }

    private Long saveUser(String role) {
        UserEntity entity = UserEntity.builder().email("blog-list-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("ブログ一覧 " + role).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }
}
