package com.mannschaft.app.bulletin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.bulletin.entity.BulletinReactionEntity;
import com.mannschaft.app.bulletin.entity.BulletinReplyEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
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
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 名無しさん第1弾（CMP-261222-2300）試練: 掲示板のスレッド・返信・添付・リアクションの投稿者匿名化（red 先行）。
 *
 * <p>正本: {@code .claude/campaigns/2026-12-24-nanashi-gungi.md}（改訂4＞3＞2＞1＞前半）。</p>
 *
 * <h3>固定する応答の契約</h3>
 * <ul>
 *   <li>スレッド {@code author} / 返信 {@code author}: 名無しの行は {@code anonymous=true}、
 *       {@code id / displayName / avatarUrl} は null。返信の {@code authorId} も null。</li>
 *   <li>在籍の行は {@code anonymous=false} で今と同じ名前と ID。BE 直書き「不明なユーザー」は返さない。</li>
 *   <li>添付 {@code createdBy}・リアクション {@code userId} は、名無しの人の分だけ null。</li>
 *   <li>スレッド・返信に閲覧者別 {@code isMine / canEdit / canDelete}。</li>
 * </ul>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("名無しさん第1弾 試練: 掲示板の投稿者匿名化契約（CMP-261222-2300）")
class BulletinNanashiAuthorContractIT extends AbstractMySqlIntegrationTest {

    private static final long ORPHAN_USER_ID = 987_650_101L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private String nonce;
    private Long teamId;
    private Long orgId;
    private Long adminId;
    private Long memberId;
    private Long supporterId;
    private Long leftId;
    private Long roleOnlyAdminId;
    private Long guestId;
    private Long systemAdminId;

    @BeforeEach
    void setUp() {
        nonce = UUID.randomUUID().toString().substring(0, 8);
        teamId = insertTeam("名無し掲示板-" + nonce);
        orgId = insertOrganization("名無し掲示板組織-" + nonce);
        adminId = user("管理者");
        memberId = user("在籍者");
        supporterId = user("応援者");
        leftId = user("脱退者");
        roleOnlyAdminId = user("ロールだけ元管理者");
        guestId = user("ゲスト");
        systemAdminId = user("運営");

        member(adminId, com.mannschaft.app.membership.domain.ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        member(memberId, com.mannschaft.app.membership.domain.ScopeType.TEAM, teamId, RoleKind.MEMBER);
        member(supporterId, com.mannschaft.app.membership.domain.ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        member(leftId, com.mannschaft.app.membership.domain.ScopeType.TEAM, teamId, RoleKind.MEMBER);
        leave(leftId, "TEAM", teamId);
        MembershipTestHelper.insertUserRole(em, roleOnlyAdminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, guestId, "GUEST", teamId, null);
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
        em.flush();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Nested
    @DisplayName("AC1/AC2/AC3 スレッドの投稿者")
    class ThreadAuthor {

        @Test
        @DisplayName("AC1: MEMBER・SUPPORTER のスレッドは今と同じ名前・ID で anonymous=false（一覧・詳細）")
        void AC1_在籍者のスレッドは今と同じ() throws Exception {
            Long memberThread = thread(memberId, "在籍者のスレッド");
            Long supporterThread = thread(supporterId, "応援者のスレッド");
            flushClear();
            JsonNode list = listThreads(adminId);
            assertNamed(find(list, memberThread).path("author"), memberId);
            assertNamed(find(list, supporterThread).path("author"), supporterId);
            assertNamed(threadDetail(memberThread, adminId).path("author"), memberId);
        }

        @Test
        @DisplayName("AC2: 脱退・ロールだけの元管理者・GUEST・SYSTEM_ADMIN のスレッドは管理者にも名無し（一覧・詳細）")
        void AC2_非在籍者のスレッドは管理者にも名無し() throws Exception {
            List<Long> authors = List.of(leftId, roleOnlyAdminId, guestId, systemAdminId);
            List<Long> threads = authors.stream().map(a -> thread(a, "非在籍のスレッド")).toList();
            flushClear();
            String body = raw("/api/v1/teams/" + teamId + "/bulletin/threads?size=50", adminId);
            JsonNode list = objectMapper.readTree(body).path("data");
            for (Long t : threads) {
                assertAnonymous(find(list, t).path("author"));
                assertAnonymous(threadDetail(t, adminId).path("author"));
            }
            for (Long a : authors) {
                assertThat(body).doesNotContain(name(a));
            }
        }

        @Test
        @DisplayName("AC3: 退会受付中は名無し・取り消しで復帰、孤児 ID も 500 にならず名無し（不明なユーザーを返さない）")
        void AC3_退会者と孤児ID() throws Exception {
            Long withdrawing = thread(memberId, "退会予定者のスレッド");
            Long orphan = thread(ORPHAN_USER_ID, "物理削除済みのスレッド");
            em.createNativeQuery("UPDATE users SET deleted_at = NOW() WHERE id = :id")
                    .setParameter("id", memberId).executeUpdate();
            flushClear();
            String body = raw("/api/v1/teams/" + teamId + "/bulletin/threads?size=50", adminId);
            JsonNode list = objectMapper.readTree(body).path("data");
            assertAnonymous(find(list, withdrawing).path("author"));
            assertAnonymous(find(list, orphan).path("author"));
            assertThat(body).as("BE 直書きの「不明なユーザー」を返さない").doesNotContain("不明なユーザー");

            em.createNativeQuery("UPDATE users SET deleted_at = NULL WHERE id = :id")
                    .setParameter("id", memberId).executeUpdate();
            flushClear();
            assertNamed(find(listThreads(adminId), withdrawing).path("author"), memberId);
        }

        @Test
        @DisplayName("AC4: 脱退→再加入で前のスレッドも名前が戻る")
        void AC4_再加入で戻る() throws Exception {
            Long t = thread(leftId, "前の期間のスレッド");
            member(leftId, com.mannschaft.app.membership.domain.ScopeType.TEAM, teamId, RoleKind.MEMBER);
            flushClear();
            assertNamed(find(listThreads(adminId), t).path("author"), leftId);
        }

        @Test
        @DisplayName("AC6: 本人のスレッドは isMine=canEdit=canDelete=true、管理者は他人の名無しスレッドを canDelete=true、一般メンバーは false"
                + "（在籍なしは掲示板を読めないため、名無しの本人の視点は予定コメント・チャットで固定）")
        void AC6_フラグ() throws Exception {
            Long own = thread(memberId, "本人のスレッド");
            Long others = thread(leftId, "脱退者のスレッド");
            flushClear();
            JsonNode self = find(listThreads(memberId), own);
            assertThat(self.path("isMine").isBoolean()).as("isMine を返す").isTrue();
            assertThat(self.path("isMine").asBoolean()).isTrue();
            assertThat(self.path("canEdit").asBoolean()).isTrue();
            assertThat(self.path("canDelete").asBoolean()).isTrue();

            JsonNode byAdmin = find(listThreads(adminId), others);
            assertThat(byAdmin.path("canDelete").isBoolean()).as("canDelete を返す").isTrue();
            assertThat(byAdmin.path("canDelete").asBoolean()).isTrue();
            assertThat(byAdmin.path("isMine").asBoolean()).isFalse();
            assertThat(byAdmin.path("canEdit").asBoolean()).isFalse();

            JsonNode byMember = find(listThreads(memberId), others);
            assertThat(byMember.path("canDelete").isBoolean()).isTrue();
            assertThat(byMember.path("canDelete").asBoolean()).isFalse();
        }
    }

    @Nested
    @DisplayName("AC2 返信・添付・リアクション")
    class RepliesAttachmentsReactions {

        @Test
        @DisplayName("AC2: 名無しの人の返信は authorId・author.id とも null、在籍者の返信は今と同じ（一覧・子返信）")
        void AC2_返信の投稿者() throws Exception {
            Long t = thread(memberId, "親スレッド");
            Long leftReply = reply(t, null, leftId, "脱退者の返信");
            reply(t, leftReply, memberId, "在籍者の子返信");
            Long memberReply = reply(t, null, memberId, "在籍者の返信");
            flushClear();
            for (String url : List.of("/api/v1/bulletin/threads/" + t + "/replies",
                    "/api/v1/teams/" + teamId + "/bulletin/threads/" + t + "/replies")) {
                String body = raw(url, adminId);
                JsonNode replies = objectMapper.readTree(body).path("data");
                JsonNode anonymous = find(replies, leftReply);
                assertThat(absent(anonymous.path("authorId"))).as("返信 authorId は null: %s", url).isTrue();
                assertAnonymous(anonymous.path("author"));
                assertThat(anonymous.path("children").get(0).path("authorId").asLong()).isEqualTo(memberId);
                assertNamed(anonymous.path("children").get(0).path("author"), memberId);
                JsonNode named = find(replies, memberReply);
                assertThat(named.path("authorId").asLong()).isEqualTo(memberId);
                assertNamed(named.path("author"), memberId);
                assertThat(body).doesNotContain(name(leftId));
            }
        }

        @Test
        @DisplayName("AC2: リアクション一覧の userId は名無しの人の分だけ null")
        void AC2_リアクションのuserId() throws Exception {
            Long t = thread(memberId, "リアクションつきスレッド");
            Long leftReaction = reaction(t, leftId, "👍");
            Long memberReaction = reaction(t, memberId, "👍");
            flushClear();
            JsonNode reactions = objectMapper.readTree(raw(
                    "/api/v1/bulletin/reactions?targetType=THREAD&targetId=" + t, adminId)).path("data");
            assertThat(absent(find(reactions, leftReaction).path("userId"))).as("名無しの userId は null").isTrue();
            assertThat(find(reactions, memberReaction).path("userId").asLong()).isEqualTo(memberId);
        }
    }

    @Nested
    @DisplayName("AC25 組織掲示板の配下チーム在籍")
    class OrganizationChildTeam {

        @Test
        @DisplayName("AC25: 配下に参加中のチームの在籍者は組織掲示板で本名、チームを抜けると名無し")
        void AC25_配下チーム経由() throws Exception {
            Long orgAdmin = user("組織管理者");
            member(orgAdmin, com.mannschaft.app.membership.domain.ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, orgAdmin, "ADMIN", null, orgId);
            em.createNativeQuery("INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, "
                            + "created_at) VALUES (:t, :o, 'ACTIVE', NOW(), NOW())")
                    .setParameter("t", teamId).setParameter("o", orgId).executeUpdate();
            Long t = save(BulletinThreadEntity.builder().scopeType(ScopeType.ORGANIZATION).scopeId(orgId)
                    .authorId(memberId).title("配下チーム在籍者の組織スレッド").body("本文").build());
            flushClear();
            String url = "/api/v1/organizations/" + orgId + "/bulletin/threads?size=50";
            assertNamed(find(objectMapper.readTree(raw(url, orgAdmin)).path("data"), t).path("author"), memberId);

            leave(memberId, "TEAM", teamId);
            flushClear();
            assertAnonymous(find(objectMapper.readTree(raw(url, orgAdmin)).path("data"), t).path("author"));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private JsonNode listThreads(Long viewer) throws Exception {
        return objectMapper.readTree(raw("/api/v1/teams/" + teamId + "/bulletin/threads?size=50", viewer)).path("data");
    }

    private JsonNode threadDetail(Long threadId, Long viewer) throws Exception {
        return objectMapper.readTree(raw("/api/v1/teams/" + teamId + "/bulletin/threads/" + threadId, viewer))
                .path("data");
    }

    private String raw(String url, Long viewer) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(viewer.toString(), null, List.of()));
        MockHttpServletResponse res = mockMvc.perform(get(url)).andReturn().getResponse();
        String body = res.getContentAsString(StandardCharsets.UTF_8);
        assertThat(res.getStatus()).as("GET %s の応答: %s", url, body).isEqualTo(200);
        return body;
    }

    private void assertAnonymous(JsonNode author) {
        assertThat(author.path("anonymous").asBoolean(false)).as("名無しの行は anonymous=true: %s", author).isTrue();
        assertThat(absent(author.path("id"))).as("author.id は null: %s", author).isTrue();
        assertThat(absent(author.path("displayName"))).as("displayName は null（文言は FE）: %s", author).isTrue();
        assertThat(absent(author.path("avatarUrl"))).as("avatarUrl は null: %s", author).isTrue();
    }

    private void assertNamed(JsonNode author, Long userId) {
        assertThat(author.path("anonymous").isBoolean()).as("在籍の行も anonymous=false を明示: %s", author).isTrue();
        assertThat(author.path("anonymous").asBoolean()).isFalse();
        assertThat(author.path("id").asLong()).isEqualTo(userId);
        assertThat(author.path("displayName").asText()).isEqualTo(name(userId));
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

    private Long thread(Long author, String title) {
        return save(BulletinThreadEntity.builder().scopeType(ScopeType.TEAM).scopeId(teamId)
                .authorId(author).title(title).body("本文").build());
    }

    private Long save(BulletinThreadEntity entity) {
        em.persist(entity);
        em.flush();
        return entity.getId();
    }

    private Long reply(Long threadId, Long parentId, Long author, String body) {
        BulletinReplyEntity entity = BulletinReplyEntity.builder().threadId(threadId).parentId(parentId)
                .authorId(author).body(body).depth(parentId == null ? 0 : 1).build();
        em.persist(entity);
        em.flush();
        return entity.getId();
    }

    private Long reaction(Long threadId, Long userId, String emoji) {
        BulletinReactionEntity entity = BulletinReactionEntity.builder().targetType(TargetType.THREAD)
                .targetId(threadId).userId(userId).emoji(emoji).createdAt(LocalDateTime.now()).build();
        em.persist(entity);
        em.flush();
        return entity.getId();
    }

    private void flushClear() {
        em.flush();
        em.clear();
    }

    private String name(Long userId) {
        return "名無BB" + userId + "-" + nonce;
    }

    private Long user(String label) {
        UserEntity entity = UserEntity.builder().email("nanashi-bb-" + UUID.randomUUID() + "@example.com")
                .lastName("試練" + label).firstName("花子").displayName("仮")
                .status(UserEntity.UserStatus.ACTIVE).isSearchable(false).locale("ja").timezone("Asia/Tokyo").build();
        em.persist(entity);
        em.flush();
        em.createNativeQuery("UPDATE users SET display_name = :n WHERE id = :id")
                .setParameter("n", name(entity.getId())).setParameter("id", entity.getId()).executeUpdate();
        return entity.getId();
    }

    private void member(Long userId, com.mannschaft.app.membership.domain.ScopeType scopeType, Long scopeId,
                        RoleKind kind) {
        MembershipTestHelper.insertMembership(em, userId, scopeType, scopeId, kind);
    }

    private void leave(Long userId, String scopeType, Long scopeId) {
        em.createNativeQuery("UPDATE memberships SET left_at = NOW(), leave_reason = 'SELF' "
                        + "WHERE user_id = :u AND scope_type = :t AND scope_id = :s AND left_at IS NULL")
                .setParameter("u", userId).setParameter("t", scopeType).setParameter("s", scopeId).executeUpdate();
    }

    private Long insertTeam(String name) {
        String slug = "nnb-" + UUID.randomUUID().toString().substring(0, 12);
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, :slug, NOW(), NOW())")
                .setParameter("name", name).setParameter("slug", slug).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }

    private Long insertOrganization(String name) {
        String slug = "nnbo-" + UUID.randomUUID().toString().substring(0, 12);
        em.createNativeQuery("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, created_at, updated_at) "
                        + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, :slug, NOW(), NOW())")
                .setParameter("name", name).setParameter("slug", slug).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }
}
