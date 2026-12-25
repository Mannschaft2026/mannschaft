package com.mannschaft.app.timeline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 名無しさん第1弾（CMP-261222-2300）試練: タイムラインの投稿者名をスコープ在籍で匿名化する契約（red 先行）。
 *
 * <p>正本: {@code .claude/campaigns/2026-12-24-nanashi-gungi.md}（改訂4＞3＞2＞1＞前半）と
 * {@code 2026-12-24-nanashi-recon.md} の裁定 R1〜R5。</p>
 *
 * <h3>ここで固定する応答の契約（実装隊はこれに合わせる）</h3>
 * <ul>
 *   <li>名無しの行: {@code user.anonymous=true}、{@code user.id / displayName / avatarUrl} は null（または欠落）、
 *       {@code author.userId / author.socialProfileId} は null。本名は応答本文のどこにも出ない。</li>
 *   <li>在籍の行: {@code user.anonymous=false}、名前・アバター・userId は今と同じ。</li>
 *   <li>投稿ごとに閲覧者別の {@code isMine / canEdit / canDelete}（サーバー判定）を返す。</li>
 *   <li>在籍の判定は memberships（MEMBER/SUPPORTER, left_at IS NULL）かつ users が引けること。
 *       user_roles だけの元管理者・GUEST・SYSTEM_ADMIN は名無し。管理者にも本名を見せない（R3）。</li>
 * </ul>
 *
 * <p>入口は既存の HTTP API（MockMvc）・実 MySQL（Testcontainers）。新設予定の判定クラスは参照しない。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("名無しさん第1弾 試練: タイムライン投稿者の匿名化契約（CMP-261222-2300）")
class TimelineNanashiAuthorContractIT extends AbstractMySqlIntegrationTest {

    private static final long ORPHAN_USER_ID = 987_650_001L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private TimelinePostRepository postRepository;
    @PersistenceContext private EntityManager em;

    private String nonce;
    private Long teamId;
    private Long otherTeamId;
    private Long orgId;

    private Long adminId;
    private Long memberId;
    private Long supporterId;
    private Long leftId;
    private Long removedId;
    private Long roleOnlyAdminId;
    private Long guestId;
    private Long systemAdminId;
    private Long withdrawnId;

    @BeforeEach
    void setUp() {
        nonce = UUID.randomUUID().toString().substring(0, 8);
        teamId = insertTeam("名無しTL-" + nonce);
        otherTeamId = insertTeam("名無しTL別-" + nonce);
        orgId = insertOrganization("名無しTL組織-" + nonce);

        adminId = user("管理者");
        memberId = user("在籍者");
        supporterId = user("応援者");
        leftId = user("脱退者");
        removedId = user("除名者");
        roleOnlyAdminId = user("ロールだけ元管理者");
        guestId = user("ゲスト");
        systemAdminId = user("運営");
        withdrawnId = user("退会受付中");

        member(adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        member(memberId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        member(supporterId, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        member(leftId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        leave(leftId, ScopeType.TEAM, teamId, "SELF");
        member(removedId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        leave(removedId, ScopeType.TEAM, teamId, "REMOVED");
        MembershipTestHelper.insertUserRole(em, roleOnlyAdminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, guestId, "GUEST", teamId, null);
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
        member(withdrawnId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        em.flush();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC1 / AC2: 在籍者は今と同じ、在籍していない人は名無し（閲覧者を問わない）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC1/AC2 フィードの投稿者")
    class FeedAuthor {

        @Test
        @DisplayName("AC1: MEMBER と SUPPORTER の投稿は名前・userId がそのまま出て anonymous=false")
        void AC1_在籍者の投稿は今と同じ名前とuserId() throws Exception {
            Long memberPost = teamPost(memberId, "在籍者の投稿");
            Long supporterPost = teamPost(supporterId, "応援者の投稿");
            flushClear();

            JsonNode posts = feedPosts(adminId);
            assertNamed(find(posts, memberPost), memberId, name(memberId));
            assertNamed(find(posts, supporterPost), supporterId, name(supporterId));
        }

        @Test
        @DisplayName("AC2: 脱退・除名・ロールだけの元管理者・GUEST・SYSTEM_ADMIN の投稿は、同スコープ ADMIN にも名無し")
        void AC2_在籍していない人の投稿は管理者にも名無し() throws Exception {
            List<Long> anonymousAuthors = List.of(leftId, removedId, roleOnlyAdminId, guestId, systemAdminId);
            List<Long> postIds = new ArrayList<>();
            for (Long author : anonymousAuthors) {
                postIds.add(teamPost(author, "非在籍の投稿"));
            }
            flushClear();

            String body = rawGet(feedUrl(), adminId);
            JsonNode posts = objectMapper.readTree(body).path("data").path("posts");
            for (int i = 0; i < postIds.size(); i++) {
                assertAnonymous(find(posts, postIds.get(i)));
            }
            assertNoSecretNames(body, anonymousAuthors);
        }

        @Test
        @DisplayName("AC2: 一般メンバーが見ても同じく名無し（閲覧者で結果が変わらない）")
        void AC2_一般メンバーから見ても名無し() throws Exception {
            Long leftPost = teamPost(leftId, "脱退者の投稿");
            flushClear();
            assertAnonymous(find(feedPosts(memberId), leftPost));
        }

        @Test
        @DisplayName("AC2補強: 代理投稿（postedAs=TEAM）は団体名・団体 ID を維持し、個人の識別子は在籍中でも返さない")
        void AC2_代理投稿は団体を出し個人を出さない() throws Exception {
            Long proxyPost = save(TimelinePostEntity.builder().scopeType(PostScopeType.TEAM).scopeId(teamId)
                    .userId(memberId).postedAsType(PostedAsType.TEAM).postedAsId(teamId)
                    .content("チーム名義の投稿").status(PostStatus.PUBLISHED).build());
            flushClear();

            String body = rawGet(feedUrl(), adminId);
            JsonNode post = find(objectMapper.readTree(body).path("data").path("posts"), proxyPost);
            assertThat(post.path("postedAs").path("type").asText()).isEqualTo("TEAM");
            assertThat(post.path("postedAs").path("id").asLong()).isEqualTo(teamId);
            assertThat(absent(post.path("author").path("userId")))
                    .as("代理投稿の個人 author.userId は在籍中でも返さない").isTrue();
            assertThat(absent(post.path("author").path("socialProfileId"))).isTrue();
            assertThat(absent(post.path("user")) || absent(post.path("user").path("id")))
                    .as("代理投稿の個人 user は返さない").isTrue();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC3: 退会受付中・取り消し・物理削除後
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC3 退会者")
    class Withdrawal {

        @Test
        @DisplayName("AC3: 退会受付中（users.deleted_at）は名無し、取り消すと名前が戻る")
        void AC3_退会受付中は名無しで取り消しで復帰() throws Exception {
            Long postId = teamPost(withdrawnId, "退会予定者の投稿");
            em.createNativeQuery("UPDATE users SET deleted_at = NOW() WHERE id = :id")
                    .setParameter("id", withdrawnId).executeUpdate();
            flushClear();
            assertAnonymous(find(feedPosts(adminId), postId));

            em.createNativeQuery("UPDATE users SET deleted_at = NULL WHERE id = :id")
                    .setParameter("id", withdrawnId).executeUpdate();
            flushClear();
            assertNamed(find(feedPosts(adminId), postId), withdrawnId, name(withdrawnId));
        }

        @Test
        @DisplayName("AC3: 物理削除後の孤児 user_id は 500 にならず名無し")
        void AC3_物理削除後の孤児IDは名無しで200() throws Exception {
            Long postId = teamPost(ORPHAN_USER_ID, "物理削除済み投稿者の投稿");
            flushClear();
            JsonNode post = find(feedPosts(adminId), postId);
            assertAnonymous(post);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC4 / AC5: 在籍の切り替わり
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC4/AC5 在籍の切り替わり")
    class MembershipTransitions {

        @Test
        @DisplayName("AC4: 脱退完了直後の GET から名無しになる")
        void AC4_脱退直後から名無し() throws Exception {
            Long postId = teamPost(memberId, "脱退前の投稿");
            flushClear();
            assertNamed(find(feedPosts(adminId), postId), memberId, name(memberId));

            leave(memberId, ScopeType.TEAM, teamId, "SELF");
            flushClear();
            assertAnonymous(find(feedPosts(adminId), postId));
        }

        @Test
        @DisplayName("AC4: 脱退→再加入で前の期間の投稿も名前が戻る")
        void AC4_再加入で前の投稿も名前が戻る() throws Exception {
            Long postId = teamPost(leftId, "前の在籍期間の投稿");
            member(leftId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            flushClear();
            assertNamed(find(feedPosts(adminId), postId), leftId, name(leftId));
        }

        @Test
        @DisplayName("AC4: アーカイブ在籍（archived_at）は名前が出る")
        void AC4_アーカイブ在籍は名前が出る() throws Exception {
            Long postId = teamPost(memberId, "アーカイブ在籍者の投稿");
            em.createNativeQuery("UPDATE memberships SET archived_at = NOW(3), archive_reason = 'RELOCATED' "
                            + "WHERE user_id = :u AND scope_type = 'TEAM' AND scope_id = :s")
                    .setParameter("u", memberId).setParameter("s", teamId).executeUpdate();
            flushClear();
            assertNamed(find(feedPosts(adminId), postId), memberId, name(memberId));
        }

        @Test
        @DisplayName("AC5: 2チーム所属で片方だけ抜けたら、抜けた側の投稿だけ名無し")
        void AC5_片方だけ抜けたら抜けた側だけ名無し() throws Exception {
            member(memberId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
            member(adminId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
            Long stayPost = save(TimelinePostEntity.builder().scopeType(PostScopeType.TEAM).scopeId(otherTeamId)
                    .userId(memberId).postedAsType(PostedAsType.USER).content("残る側の投稿")
                    .status(PostStatus.PUBLISHED).build());
            Long leavePost = teamPost(memberId, "抜ける側の投稿");
            leave(memberId, ScopeType.TEAM, teamId, "SELF");
            flushClear();

            assertAnonymous(find(feedPosts(adminId), leavePost));
            JsonNode other = objectMapper.readTree(rawGet(
                    "/api/v1/timeline/feed?scopeType=TEAM&scopeId=" + otherTeamId + "&limit=50", adminId));
            assertNamed(find(other.path("data").path("posts"), stayPost), memberId, name(memberId));
        }

        @Test
        @DisplayName("AC5: 配下配信の組織投稿は、配下チームの閲覧者から見ても発信元組織の在籍で判定する")
        void AC5_配下配信は発信元組織で判定() throws Exception {
            linkTeamToOrganization(teamId, orgId);
            Long orgAuthor = user("組織直属の投稿者");
            member(orgAuthor, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
            Long orgPost = save(TimelinePostEntity.builder().scopeType(PostScopeType.ORGANIZATION).scopeId(orgId)
                    .deliveryScope(PostDeliveryScope.CHILDREN).userId(orgAuthor).postedAsType(PostedAsType.USER)
                    .content("配下配信の組織投稿").status(PostStatus.PUBLISHED).build());
            flushClear();
            // 配下チームの一般メンバー（組織には直属しない）が個人集約フィードで見る
            JsonNode before = objectMapper.readTree(rawGet("/api/v1/timeline/my?limit=50", memberId));
            assertNamed(find(before.path("data").path("posts"), orgPost), orgAuthor, name(orgAuthor));

            // 投稿者が組織を抜けた（配下チームにも在籍しない）→ 閲覧側のチーム在籍に関係なく名無し
            leave(orgAuthor, ScopeType.ORGANIZATION, orgId, "SELF");
            flushClear();
            JsonNode after = objectMapper.readTree(rawGet("/api/v1/timeline/my?limit=50", memberId));
            assertAnonymous(find(after.path("data").path("posts"), orgPost));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC25: 組織スコープは「直属 ∪ 配下参加チームの在籍」で本名（R5）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC25 組織スコープの配下チーム在籍")
    class OrganizationChildTeam {

        private Long orgAdminId;

        @BeforeEach
        void orgSetUp() {
            orgAdminId = user("組織管理者");
            member(orgAdminId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, orgAdminId, "ADMIN", null, orgId);
            linkTeamToOrganization(teamId, orgId);
            em.flush();
        }

        @Test
        @DisplayName("AC25: 組織直属でなくても、配下に参加中のチームの在籍者は組織投稿で本名")
        void AC25_配下チーム経由の現役は本名() throws Exception {
            Long postId = orgPost(memberId);
            flushClear();
            assertNamed(find(orgFeedPosts(orgAdminId), postId), memberId, name(memberId));
        }

        @Test
        @DisplayName("AC25: 配下チームを抜けた後は組織投稿でも名無し")
        void AC25_配下チームを抜けたら名無し() throws Exception {
            Long postId = orgPost(memberId);
            leave(memberId, ScopeType.TEAM, teamId, "SELF");
            flushClear();
            assertAnonymous(find(orgFeedPosts(orgAdminId), postId));
        }

        @Test
        @DisplayName("AC25: チームが配下を外れた後は組織投稿でも名無し")
        void AC25_チームが配下を外れたら名無し() throws Exception {
            Long postId = orgPost(memberId);
            em.createNativeQuery("DELETE FROM team_org_memberships WHERE team_id = :t AND organization_id = :o")
                    .setParameter("t", teamId).setParameter("o", orgId).executeUpdate();
            flushClear();
            assertAnonymous(find(orgFeedPosts(orgAdminId), postId));
        }

        private Long orgPost(Long author) {
            return save(TimelinePostEntity.builder().scopeType(PostScopeType.ORGANIZATION).scopeId(orgId)
                    .userId(author).postedAsType(PostedAsType.USER).content("組織の投稿")
                    .status(PostStatus.PUBLISHED).build());
        }

        private JsonNode orgFeedPosts(Long viewer) throws Exception {
            return objectMapper.readTree(rawGet(
                    "/api/v1/timeline/feed?scopeType=ORGANIZATION&scopeId=" + orgId + "&limit=50", viewer))
                    .path("data").path("posts");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC6: 本人・操作可否のフラグ（名無しの行でもサーバー判定どおり）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC6 isMine / canEdit / canDelete")
    class OwnershipFlags {

        @Test
        @DisplayName("AC6 前提（回帰）: ロールだけの元管理者はチームのフィードを読めない＝名無しの本人が自分の行を見る経路はタイムラインに無い")
        void AC6前提_名無しの本人はフィードを読めない() throws Exception {
            teamPost(roleOnlyAdminId, "名無しになる本人の投稿");
            flushClear();
            as(roleOnlyAdminId);
            MockHttpServletResponse res = mockMvc.perform(get("/api/v1/timeline/feed")
                    .param("scopeType", "TEAM").param("scopeId", teamId.toString()).param("limit", "50"))
                    .andReturn().getResponse();
            assertThat(res.getStatus()).as("在籍なしは今どおり 403（名無しの本人のフラグは予定コメント・チャットで固定）")
                    .isEqualTo(403);
        }

        @Test
        @DisplayName("AC6: 管理者には他人（名無し）の投稿の削除権限がそのまま canDelete=true、isMine/canEdit=false")
        void AC6_管理者の削除権限はそのまま() throws Exception {
            Long postId = teamPost(leftId, "脱退者の投稿");
            flushClear();
            JsonNode post = find(feedPosts(adminId), postId);
            assertThat(post.path("isMine").isBoolean()).as("isMine を返す").isTrue();
            assertThat(post.path("isMine").asBoolean()).isFalse();
            assertThat(post.path("canEdit").asBoolean()).isFalse();
            assertThat(post.path("canDelete").isBoolean()).as("canDelete を返す").isTrue();
            assertThat(post.path("canDelete").asBoolean()).isTrue();
        }

        @Test
        @DisplayName("AC6: 一般メンバーには他人の投稿で canDelete=false、自分の投稿で isMine=canEdit=canDelete=true")
        void AC6_一般メンバーのフラグ() throws Exception {
            Long othersPost = teamPost(leftId, "脱退者の投稿");
            Long ownPost = teamPost(memberId, "自分の投稿");
            flushClear();
            JsonNode posts = feedPosts(memberId);
            JsonNode others = find(posts, othersPost);
            assertThat(others.path("canDelete").isBoolean()).as("canDelete を返す").isTrue();
            assertThat(others.path("canDelete").asBoolean()).isFalse();
            JsonNode own = find(posts, ownPost);
            assertThat(own.path("isMine").asBoolean()).isTrue();
            assertThat(own.path("canEdit").asBoolean()).isTrue();
            assertThat(own.path("canDelete").asBoolean()).isTrue();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC7 / AC11: すべての入口で判定が一致する
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC7/AC11 入口の一致")
    class Entrances {

        @Test
        @DisplayName("AC7: /users/{旧userId}/posts に、名無しになる行が出ない")
        void AC7_ユーザー別一覧に名無し行が出ない() throws Exception {
            Long postId = teamPost(leftId, "脱退者の投稿");
            flushClear();
            JsonNode data = objectMapper.readTree(
                    rawGet("/api/v1/timeline/users/" + leftId + "/posts?size=50", adminId)).path("data");
            List<Long> ids = new ArrayList<>();
            data.forEach(p -> ids.add(p.path("id").asLong()));
            assertThat(ids).as("旧 userId から名無しの投稿へ辿れない").doesNotContain(postId);
        }

        @Test
        @DisplayName("AC11: 投稿詳細 API は名無しの行で author.userId / socialProfileId を返さない")
        void AC11_詳細で識別子を返さない() throws Exception {
            Long postId = teamPost(leftId, "脱退者の投稿");
            flushClear();
            String body = rawGet("/api/v1/timeline/posts/" + postId, adminId);
            JsonNode data = objectMapper.readTree(body).path("data");
            assertThat(absent(data.path("author").path("userId"))).as("詳細の author.userId").isTrue();
            assertThat(absent(data.path("author").path("socialProfileId"))).isTrue();
            assertNoSecretNames(body, List.of(leftId));
        }

        @Test
        @DisplayName("AC11: 詳細の recentReplies と返信一覧でも名無しの判定が一致する")
        void AC11_返信でも一致() throws Exception {
            Long parentId = teamPost(memberId, "親投稿");
            Long replyId = save(TimelinePostEntity.builder().scopeType(PostScopeType.TEAM).scopeId(teamId)
                    .userId(leftId).postedAsType(PostedAsType.USER).parentId(parentId)
                    .content("脱退者の返信").status(PostStatus.PUBLISHED).build());
            em.createNativeQuery("UPDATE timeline_posts SET reply_count = 1 WHERE id = :id")
                    .setParameter("id", parentId).executeUpdate();
            flushClear();

            JsonNode replies = objectMapper.readTree(
                    rawGet("/api/v1/timeline/posts/" + parentId + "/replies?limit=50", adminId))
                    .path("data").path("posts");
            assertAnonymous(find(replies, replyId));

            JsonNode recent = objectMapper.readTree(rawGet("/api/v1/timeline/posts/" + parentId, adminId))
                    .path("data").path("recentReplies");
            if (recent.isArray() && recent.size() > 0) {
                assertAnonymous(find(recent, replyId));
            }
        }

        @Test
        @DisplayName("AC11/AC6: 更新応答（PATCH）も一覧と同じ組立てで anonymous と isMine/canEdit/canDelete を返す（編集できるのは在籍中の本人だけ）")
        void AC11_更新応答も同じ組立て() throws Exception {
            Long postId = teamPost(memberId, "在籍者の投稿");
            flushClear();
            as(memberId);
            MockHttpServletResponse res = mockMvc.perform(patch("/api/v1/timeline/posts/" + postId)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"content\":\"更新後の本文\"}"))
                    .andReturn().getResponse();
            assertThat(res.getStatus()).as("本人は更新できる").isEqualTo(200);
            JsonNode data = objectMapper.readTree(res.getContentAsString(StandardCharsets.UTF_8)).path("data");
            assertThat(data.path("user").path("anonymous").isBoolean()).as("更新応答も anonymous を明示: %s", data)
                    .isTrue();
            assertThat(data.path("user").path("anonymous").asBoolean()).isFalse();
            assertThat(data.path("isMine").asBoolean()).as("更新応答の isMine").isTrue();
            assertThat(data.path("canEdit").asBoolean()).isTrue();
        }

        @Test
        @DisplayName("AC11: リポスト元（repostOfId で辿る元投稿）は元投稿のスコープで判定して名無し、リポストした在籍者の行は本名")
        void AC11_リポスト元でも名無し() throws Exception {
            Long originalId = teamPost(leftId, "脱退者の元投稿");
            Long repostId = save(TimelinePostEntity.builder().scopeType(PostScopeType.TEAM).scopeId(teamId)
                    .userId(memberId).postedAsType(PostedAsType.USER).repostOfId(originalId)
                    .status(PostStatus.PUBLISHED).build());
            flushClear();

            JsonNode feed = feedPosts(adminId);
            JsonNode repost = find(feed, repostId);
            assertThat(repost.path("content").path("repostOfId").asLong()).as("リポストは元投稿を指す")
                    .isEqualTo(originalId);
            assertNamed(repost, memberId, name(memberId));
            assertAnonymous(find(feed, originalId));

            String detail = rawGet("/api/v1/timeline/posts/" + originalId, adminId);
            JsonNode original = objectMapper.readTree(detail).path("data");
            assertThat(absent(original.path("author").path("userId"))).as("リポスト元の詳細の author.userId").isTrue();
            assertThat(absent(original.path("author").path("socialProfileId"))).isTrue();
            assertNoSecretNames(detail, List.of(leftId));
        }

        @Test
        @DisplayName("AC11: ピン留め応答（POST /{id}/pin）と /pinned 一覧でも名無し")
        void AC11_ピン留めでも名無し() throws Exception {
            Long postId = teamPost(leftId, "脱退者の投稿");
            flushClear();
            as(adminId);
            MockHttpServletResponse res = mockMvc.perform(post("/api/v1/timeline/posts/" + postId + "/pin")
                    .param("pinned", "true")).andReturn().getResponse();
            assertThat(res.getStatus()).as("管理者はピン留めできる").isEqualTo(200);
            assertAnonymous(objectMapper.readTree(res.getContentAsString(StandardCharsets.UTF_8)).path("data"));
            flushClear();

            JsonNode pinned = objectMapper.readTree(rawGet(
                    "/api/v1/timeline/pinned?scopeType=TEAM&scopeId=" + teamId, adminId)).path("data");
            assertAnonymous(find(pinned, postId));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC21: 第1弾の外は今と変わらない（回帰）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC21 第1弾の外（回帰）")
    class OutOfScopeRegression {

        @Test
        @DisplayName("AC21: 個人（PERSONAL）の投稿は、どこにも在籍しない投稿者でも名前・userId が今と同じ")
        void AC21_個人投稿は今と同じ() throws Exception {
            Long loner = user("無所属");
            Long postId = save(TimelinePostEntity.builder().scopeType(PostScopeType.PERSONAL).scopeId(loner)
                    .userId(loner).postedAsType(PostedAsType.USER).content("個人の投稿")
                    .status(PostStatus.PUBLISHED).build());
            flushClear();
            JsonNode data = objectMapper.readTree(rawGet(
                    "/api/v1/timeline/feed?scopeType=PERSONAL&scopeId=" + loner + "&limit=50", loner))
                    .path("data").path("posts");
            JsonNode post = find(data, postId);
            assertThat(post.path("user").path("id").asLong()).isEqualTo(loner);
            assertThat(post.path("user").path("displayName").asText()).isEqualTo(name(loner));
            assertThat(post.path("author").path("userId").asLong()).isEqualTo(loner);
        }

        @Test
        @DisplayName("AC21: 公開（PUBLIC）の投稿は名前・userId が今と同じ")
        void AC21_公開投稿は今と同じ() throws Exception {
            Long loner = user("公開投稿者");
            Long postId = save(TimelinePostEntity.builder().scopeType(PostScopeType.PUBLIC).scopeId(0L)
                    .userId(loner).postedAsType(PostedAsType.USER).content("公開の投稿")
                    .status(PostStatus.PUBLISHED).build());
            flushClear();
            JsonNode posts = objectMapper.readTree(
                    rawGet("/api/v1/timeline/feed?scopeType=PUBLIC&scopeId=0&limit=50", memberId))
                    .path("data").path("posts");
            JsonNode post = find(posts, postId);
            assertThat(post.path("user").path("id").asLong()).isEqualTo(loner);
            assertThat(post.path("user").path("displayName").asText()).isEqualTo(name(loner));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private String feedUrl() {
        return "/api/v1/timeline/feed?scopeType=TEAM&scopeId=" + teamId + "&limit=50";
    }

    private JsonNode feedPosts(Long viewer) throws Exception {
        return objectMapper.readTree(rawGet(feedUrl(), viewer)).path("data").path("posts");
    }

    private String rawGet(String url, Long viewer) throws Exception {
        as(viewer);
        MockHttpServletRequestBuilder request = get(url);
        MockHttpServletResponse res = mockMvc.perform(request).andReturn().getResponse();
        String body = res.getContentAsString(StandardCharsets.UTF_8);
        assertThat(res.getStatus()).as("GET %s の応答: %s", url, body).isEqualTo(200);
        return body;
    }

    private void assertAnonymous(JsonNode post) {
        assertThat(post.isMissingNode()).as("投稿が応答に含まれる").isFalse();
        JsonNode user = post.path("user");
        assertThat(user.path("anonymous").asBoolean(false))
                .as("名無しの行は user.anonymous=true（投稿: %s）", post).isTrue();
        assertThat(absent(user.path("id"))).as("user.id は null（投稿: %s）", post).isTrue();
        assertThat(absent(user.path("displayName"))).as("user.displayName は null（文言は FE が持つ）").isTrue();
        assertThat(absent(user.path("avatarUrl"))).as("user.avatarUrl は null").isTrue();
        assertThat(absent(post.path("author").path("userId"))).as("author.userId は null").isTrue();
        assertThat(absent(post.path("author").path("socialProfileId"))).as("author.socialProfileId は null").isTrue();
    }

    private void assertNamed(JsonNode post, Long userId, String displayName) {
        assertThat(post.isMissingNode()).as("投稿が応答に含まれる").isFalse();
        JsonNode user = post.path("user");
        assertThat(user.path("anonymous").isBoolean()).as("在籍の行も anonymous=false を明示する（投稿: %s）", post)
                .isTrue();
        assertThat(user.path("anonymous").asBoolean()).isFalse();
        assertThat(user.path("id").asLong()).isEqualTo(userId);
        assertThat(user.path("displayName").asText()).isEqualTo(displayName);
        assertThat(post.path("author").path("userId").asLong()).isEqualTo(userId);
    }

    private void assertNoSecretNames(String body, List<Long> userIds) {
        for (Long id : userIds) {
            assertThat(body).as("本名（表示名）が応答本文に出ない: userId=%s", id).doesNotContain(name(id));
        }
    }

    private static boolean absent(JsonNode node) {
        return node.isMissingNode() || node.isNull();
    }

    private JsonNode find(JsonNode array, Long id) {
        for (JsonNode node : array) {
            if (node.path("id").asLong() == id) {
                return node;
            }
        }
        throw new AssertionError("id=" + id + " が応答に無い: " + array);
    }

    private Long teamPost(Long author, String content) {
        return save(TimelinePostEntity.builder().scopeType(PostScopeType.TEAM).scopeId(teamId).userId(author)
                .postedAsType(PostedAsType.USER).content(content).status(PostStatus.PUBLISHED).build());
    }

    private Long save(TimelinePostEntity entity) {
        Long id = postRepository.save(entity).getId();
        em.flush();
        return id;
    }

    private void flushClear() {
        em.flush();
        em.clear();
    }

    private void as(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private String name(Long userId) {
        return "名無TL" + userId + "-" + nonce;
    }

    private Long user(String label) {
        UserEntity entity = UserEntity.builder().email("nanashi-tl-" + UUID.randomUUID() + "@example.com")
                .lastName("試練" + label).firstName("太郎").displayName("仮")
                .status(UserEntity.UserStatus.ACTIVE).isSearchable(false).locale("ja").timezone("Asia/Tokyo").build();
        em.persist(entity);
        em.flush();
        em.createNativeQuery("UPDATE users SET display_name = :n WHERE id = :id")
                .setParameter("n", name(entity.getId())).setParameter("id", entity.getId()).executeUpdate();
        return entity.getId();
    }

    private void member(Long userId, ScopeType scopeType, Long scopeId, RoleKind kind) {
        MembershipTestHelper.insertMembership(em, userId, scopeType, scopeId, kind);
    }

    private void leave(Long userId, ScopeType scopeType, Long scopeId, String reason) {
        em.createNativeQuery("UPDATE memberships SET left_at = NOW(), leave_reason = :r "
                        + "WHERE user_id = :u AND scope_type = :t AND scope_id = :s AND left_at IS NULL")
                .setParameter("r", reason).setParameter("u", userId).setParameter("t", scopeType.name())
                .setParameter("s", scopeId).executeUpdate();
    }

    private Long insertTeam(String name) {
        String slug = "nnt-" + UUID.randomUUID().toString().substring(0, 12);
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, :slug, NOW(), NOW())")
                .setParameter("name", name).setParameter("slug", slug).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }

    private Long insertOrganization(String name) {
        String slug = "nno-" + UUID.randomUUID().toString().substring(0, 12);
        em.createNativeQuery("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, created_at, updated_at) "
                        + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, :slug, NOW(), NOW())")
                .setParameter("name", name).setParameter("slug", slug).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }

    private void linkTeamToOrganization(Long team, Long org) {
        em.createNativeQuery("INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, "
                        + "created_at) VALUES (:t, :o, 'ACTIVE', NOW(), NOW())")
                .setParameter("t", team).setParameter("o", org).executeUpdate();
    }
}
