package com.mannschaft.app.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.entity.ChatMessageReactionEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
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
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 名無しさん第1弾（CMP-261222-2300）試練: チャット（TEAM 系・ORG 系チャンネル）の送信者匿名化と単件取得 API（red 先行）。
 *
 * <p>正本: {@code .claude/campaigns/2026-12-24-nanashi-gungi.md}（AC1〜AC6・AC10・AC14・AC19・AC21・AC22・AC25）。
 * 配信とコミットの順序（AC17・AC18・AC22 の配信件数・AC16）は実トランザクションが要るため
 * {@link ChatNanashiDeliveryTransactionIT} に分ける。</p>
 *
 * <h3>固定する応答の契約</h3>
 * <ul>
 *   <li>名無しの行: {@code senderId=null}、{@code sender.anonymous=true}、{@code sender.id / displayName / avatarUrl} は null。
 *       リアクション {@code userId} も名無しの人の分は null。BE 直書きの「ユーザー」は返さない。</li>
 *   <li>REST の各メッセージに閲覧者別の {@code isMine / canEdit / canDelete}。</li>
 *   <li>単件取得 {@code GET /api/v1/chat/channels/{channelId}/messages/{messageId}}（新設）: 応答は一覧と同じ組立て。
 *       閲覧権限なしは一覧と同じ拒否、別チャンネル・不在・送信前の予約（作成者本人以外）は 404 / CHAT_002。</li>
 * </ul>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("名無しさん第1弾 試練: チャット送信者の匿名化と単件取得（CMP-261222-2300）")
class ChatNanashiSenderContractIT extends AbstractMySqlIntegrationTest {

    private static final long ORPHAN_USER_ID = 987_650_401L;
    private static final long MISSING_MESSAGE_ID = 987_650_499L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private String nonce;
    private Long teamId;
    private Long orgId;
    private Long adminId;
    private Long memberId;
    private Long leftId;
    private Long roleOnlyAdminId;
    private Long outsiderId;
    private Long channelId;
    private Long otherChannelId;

    @BeforeEach
    void setUp() {
        nonce = UUID.randomUUID().toString().substring(0, 8);
        teamId = insertTeam("名無しチャット");
        orgId = insertOrganization("名無しチャット組織");
        adminId = user("管理者");
        memberId = user("在籍者");
        leftId = user("脱退者");
        roleOnlyAdminId = user("ロールだけ元管理者");
        outsiderId = user("部外者");

        MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, leftId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        leave(leftId, "TEAM", teamId);
        MembershipTestHelper.insertUserRole(em, roleOnlyAdminId, "ADMIN", teamId, null);

        channelId = channel(ChannelType.TEAM_PUBLIC, teamId, null, "名無し公開");
        otherChannelId = channel(ChannelType.TEAM_PUBLIC, teamId, null, "名無し別部屋");
        for (Long u : List.of(adminId, memberId, leftId, roleOnlyAdminId)) {
            channelMember(channelId, u, u.equals(adminId) ? ChannelMemberRole.OWNER : ChannelMemberRole.MEMBER);
        }
        channelMember(otherChannelId, adminId, ChannelMemberRole.OWNER);
        em.flush();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Nested
    @DisplayName("AC1/AC2/AC3 一覧の送信者")
    class ListSender {

        @Test
        @DisplayName("AC1: 在籍メンバーの発言は今と同じ senderId・名前で anonymous=false")
        void AC1_在籍者の発言は今と同じ() throws Exception {
            Long m = message(channelId, memberId, "在籍者の発言");
            flushClear();
            assertNamed(find(messages(adminId), m), memberId);
        }

        @Test
        @DisplayName("AC2: 脱退・ロールだけの元管理者の発言は管理者にも名無し")
        void AC2_非在籍者の発言は名無し() throws Exception {
            Long left = message(channelId, leftId, "脱退者の発言");
            Long roleOnly = message(channelId, roleOnlyAdminId, "ロールだけ元管理者の発言");
            flushClear();
            String body = raw(get("/api/v1/chat/channels/" + channelId + "/messages?limit=50"), adminId, 200);
            JsonNode list = objectMapper.readTree(body).path("data");
            assertAnonymous(find(list, left));
            assertAnonymous(find(list, roleOnly));
            assertThat(body).doesNotContain(name(leftId)).doesNotContain(name(roleOnlyAdminId));
        }

        @Test
        @DisplayName("AC3: 退会受付中・孤児 ID の発言も名無し（「ユーザー」の直書きを返さない・500 にしない）")
        void AC3_退会者と孤児ID() throws Exception {
            Long withdrawing = message(channelId, memberId, "退会予定者の発言");
            Long orphan = message(channelId, ORPHAN_USER_ID, "物理削除済みの発言");
            em.createNativeQuery("UPDATE users SET deleted_at = NOW() WHERE id = :id")
                    .setParameter("id", memberId).executeUpdate();
            flushClear();
            JsonNode list = messages(adminId);
            assertAnonymous(find(list, withdrawing));
            assertAnonymous(find(list, orphan));
        }

        @Test
        @DisplayName("AC2: 一覧のリアクションで、名無しの人の userId は null（在籍者の userId は残る）")
        void AC2_リアクションのuserId() throws Exception {
            Long m = message(channelId, memberId, "リアクションされる発言");
            reaction(m, leftId);
            reaction(m, adminId);
            em.createNativeQuery("UPDATE chat_messages SET reaction_count = 2 WHERE id = :id")
                    .setParameter("id", m).executeUpdate();
            flushClear();
            JsonNode reactions = find(messages(adminId), m).path("engagement").path("reactions");
            assertThat(reactions.size()).isEqualTo(2);
            boolean namedSeen = false;
            int anonymous = 0;
            for (JsonNode r : reactions) {
                if (absent(r.path("userId"))) {
                    anonymous++;
                } else {
                    assertThat(r.path("userId").asLong()).as("userId が残るのは在籍者（管理者）だけ: %s", reactions)
                            .isEqualTo(adminId);
                    namedSeen = true;
                }
            }
            assertThat(anonymous).as("脱退者のリアクションの userId は null").isEqualTo(1);
            assertThat(namedSeen).isTrue();
        }

        @Test
        @DisplayName("AC14/P2-2(4回目): 名無しの対象の本人は、自分のリアクションを myReactions で見分けて 追加→再取得→取り消し できる")
        void AC14_名無しの本人は自分のリアクションを取り消せる() throws Exception {
            Long m = message(channelId, memberId, "リアクションされる発言");
            flushClear();

            raw(post("/api/v1/chat/messages/" + m + "/reactions").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"emoji\":\"👍\"}"), roleOnlyAdminId, 201);
            reaction(m, adminId);
            flushClear();

            JsonNode self = find(messages(roleOnlyAdminId), m);
            JsonNode reactions = self.path("engagement").path("reactions");
            assertThat(reactions.size()).isEqualTo(2);
            assertThat(reactions.findValues("userId")).as("名無しの本人の userId は載らない（第三者と同じ見え方）")
                    .noneMatch(v -> v.asLong() == roleOnlyAdminId);
            assertThat(self.path("myReactions").isArray()).as("REST は閲覧者本人のリアクションを返す: %s", self).isTrue();
            assertThat(texts(self.path("myReactions"))).as("自分の 👍 だけ（同じ絵文字の管理者のリアクションは数に入れず、絵文字で返す）")
                    .containsExactly("👍");
            String single = raw(get("/api/v1/chat/channels/" + channelId + "/messages/" + m), roleOnlyAdminId, 200);
            assertThat(texts(objectMapper.readTree(single).path("data").path("myReactions")))
                    .as("単件取得も閲覧者本人の分を返す").containsExactly("👍");
            assertThat(texts(find(messages(memberId), m).path("myReactions")))
                    .as("リアクションしていない閲覧者の myReactions は空").isEmpty();

            raw(delete("/api/v1/chat/messages/" + m + "/reactions").param("emoji", "👍"), roleOnlyAdminId, 204);
            flushClear();
            JsonNode after = find(messages(roleOnlyAdminId), m);
            assertThat(texts(after.path("myReactions"))).as("取り消した後は空").isEmpty();
            assertThat(after.path("engagement").path("reactions").size()).as("管理者のリアクションは残る").isEqualTo(1);
        }

        @Test
        @DisplayName("AC2/P3-1(5回目): リアクション追加の 201 応答で、名無しの対象の本人の userId は null（在籍者の userId は残る）")
        void AC2_リアクション追加の応答のuserId() throws Exception {
            Long m = message(channelId, memberId, "リアクションされる発言");
            flushClear();

            JsonNode anonymous = objectMapper.readTree(raw(post("/api/v1/chat/messages/" + m + "/reactions")
                    .contentType(MediaType.APPLICATION_JSON).content("{\"emoji\":\"👍\"}"), roleOnlyAdminId, 201))
                    .path("data");
            assertThat(anonymous.path("emoji").asText()).isEqualTo("👍");
            assertThat(absent(anonymous.path("userId"))).as("名無しの対象の本人の userId は載らない: %s", anonymous).isTrue();

            JsonNode named = objectMapper.readTree(raw(post("/api/v1/chat/messages/" + m + "/reactions")
                    .contentType(MediaType.APPLICATION_JSON).content("{\"emoji\":\"🎉\"}"), adminId, 201))
                    .path("data");
            assertThat(named.path("userId").asLong()).as("在籍者の userId は残る: %s", named).isEqualTo(adminId);
        }

        @Test
        @DisplayName("AC6: 名無しの本人には isMine=canEdit=canDelete=true、管理者は他人の名無し発言を canDelete=true")
        void AC6_フラグ() throws Exception {
            Long own = message(channelId, roleOnlyAdminId, "名無しの本人の発言");
            Long others = message(channelId, leftId, "脱退者の発言");
            flushClear();
            JsonNode self = find(messages(roleOnlyAdminId), own);
            assertAnonymous(self);
            assertThat(self.path("isMine").isBoolean()).as("isMine を返す").isTrue();
            assertThat(self.path("isMine").asBoolean()).isTrue();
            assertThat(self.path("canEdit").asBoolean()).isTrue();
            assertThat(self.path("canDelete").asBoolean()).isTrue();
            JsonNode byAdmin = find(messages(adminId), others);
            assertThat(byAdmin.path("canDelete").isBoolean()).as("canDelete を返す").isTrue();
            assertThat(byAdmin.path("canDelete").asBoolean()).isTrue();
            assertThat(byAdmin.path("isMine").asBoolean()).isFalse();
            JsonNode byMember = find(messages(memberId), others);
            assertThat(byMember.path("canDelete").isBoolean()).isTrue();
            assertThat(byMember.path("canDelete").asBoolean()).isFalse();
        }
    }

    @Nested
    @DisplayName("AC10/AC14 ピン留め・アクティブスレッド")
    class PinAndThreads {

        @Test
        @DisplayName("AC10: ピン留めの REST 応答に名無しの行の ID が載らない")
        void AC10_ピン留め応答() throws Exception {
            Long m = message(channelId, leftId, "脱退者の発言");
            flushClear();
            String body = raw(post("/api/v1/chat/messages/" + m + "/pin").param("pinned", "true"), adminId, 200);
            assertAnonymous(objectMapper.readTree(body).path("data"));
        }

        @Test
        @DisplayName("AC14: アクティブスレッド一覧の senderId は名無しの行で null")
        void AC14_アクティブスレッド() throws Exception {
            Long root = message(channelId, leftId, "脱退者のスレッド根");
            em.createNativeQuery("UPDATE chat_messages SET reply_count = 1 WHERE id = :id")
                    .setParameter("id", root).executeUpdate();
            em.persist(ChatMessageEntity.builder().channelId(channelId).senderId(memberId).parentId(root)
                    .rootId(root).depth(1).body("返信").build());
            flushClear();
            JsonNode threads = objectMapper.readTree(raw(
                    get("/api/v1/chat/channels/" + channelId + "/threads"), adminId, 200)).path("data");
            JsonNode item = find(threads, root);
            assertThat(absent(item.path("senderId"))).as("名無しの行の senderId は null: %s", item).isTrue();
        }
    }

    @Nested
    @DisplayName("AC19/AC22 単件取得 API（新設）")
    class SingleFetch {

        @Test
        @DisplayName("AC19: 閲覧できるメンバーは一覧と同じ組立てで 1 件取れ、名無しの行は userId 系が null")
        void AC19_単件取得の正常() throws Exception {
            Long named = message(channelId, memberId, "在籍者の発言");
            Long anonymous = message(channelId, leftId, "脱退者の発言");
            flushClear();
            JsonNode namedBody = objectMapper.readTree(raw(
                    get("/api/v1/chat/channels/" + channelId + "/messages/" + named), adminId, 200)).path("data");
            assertNamed(namedBody, memberId);
            JsonNode anonymousBody = objectMapper.readTree(raw(
                    get("/api/v1/chat/channels/" + channelId + "/messages/" + anonymous), adminId, 200))
                    .path("data");
            assertAnonymous(anonymousBody);
            assertThat(anonymousBody.path("canDelete").asBoolean()).as("閲覧者別フラグも一覧と同じ").isTrue();
        }

        @Test
        @DisplayName("AC19: 閲覧権限なしは一覧と同じ拒否（ステータス・エラーコードまで一致）")
        void AC19_閲覧権限なしは一覧と同じ拒否() throws Exception {
            Long m = message(channelId, memberId, "在籍者の発言");
            flushClear();
            JsonNode listDenied = summarize(get("/api/v1/chat/channels/" + channelId + "/messages"), outsiderId);
            JsonNode singleDenied = summarize(
                    get("/api/v1/chat/channels/" + channelId + "/messages/" + m), outsiderId);
            assertThat(listDenied.path("code").asText()).isIn("CHAT_001", "CHAT_005");
            assertThat(singleDenied).isEqualTo(listDenied);
        }

        @Test
        @DisplayName("AC19: 閲覧できるチャンネルで、別チャンネルの messageId と不在 ID は同じ 404 / CHAT_002")
        void AC19_別チャンネルと不在は同じ404() throws Exception {
            Long elsewhere = message(otherChannelId, adminId, "別部屋の発言");
            flushClear();
            JsonNode cross = summarize(
                    get("/api/v1/chat/channels/" + channelId + "/messages/" + elsewhere), adminId);
            JsonNode missing = summarize(
                    get("/api/v1/chat/channels/" + channelId + "/messages/" + MISSING_MESSAGE_ID), adminId);
            assertThat(missing.path("status").asInt()).isEqualTo(404);
            assertThat(missing.path("code").asText()).isEqualTo("CHAT_002");
            assertThat(cross).isEqualTo(missing);
        }

        @Test
        @DisplayName("AC22: 送信前の予約メッセージは作成者本人以外の単件取得で 404 / CHAT_002、本人は取れる")
        void AC22_送信前の予約は本人以外404() throws Exception {
            ChatMessageEntity scheduled = ChatMessageEntity.builder().channelId(channelId).senderId(memberId)
                    .body("予約の発言").scheduledAt(LocalDateTime.now().plusDays(1)).build();
            em.persist(scheduled);
            flushClear();
            String url = "/api/v1/chat/channels/" + channelId + "/messages/" + scheduled.getId();
            JsonNode byOther = summarize(get(url), adminId);
            assertThat(byOther.path("status").asInt()).isEqualTo(404);
            assertThat(byOther.path("code").asText()).isEqualTo("CHAT_002");
            raw(get(url), memberId, 200);
        }
    }

    @Nested
    @DisplayName("AC21/AC25 第1弾の外・組織チャンネル")
    class OutOfScopeAndOrganization {

        @Test
        @DisplayName("AC21: DM の発言は、どこにも在籍しない送信者でも名前・senderId が今と同じ")
        void AC21_DMは今と同じ() throws Exception {
            Long dm = channel(ChannelType.DM, null, null, null);
            channelMember(dm, outsiderId, ChannelMemberRole.OWNER);
            channelMember(dm, memberId, ChannelMemberRole.MEMBER);
            Long m = message(dm, outsiderId, "DM の発言");
            flushClear();
            JsonNode msg = find(objectMapper.readTree(raw(
                    get("/api/v1/chat/channels/" + dm + "/messages?limit=50"), memberId, 200)).path("data"), m);
            assertThat(msg.path("senderId").asLong()).isEqualTo(outsiderId);
            assertThat(msg.path("sender").path("id").asLong()).isEqualTo(outsiderId);
            assertThat(msg.path("sender").path("displayName").asText()).isEqualTo(name(outsiderId));
        }

        @Test
        @DisplayName("AC25: ORG チャンネルで、配下参加チームの在籍者は本名、チームを抜けると名無し")
        void AC25_組織チャンネルの配下チーム在籍() throws Exception {
            Long orgAdmin = user("組織管理者");
            MembershipTestHelper.insertMembership(em, orgAdmin, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, orgAdmin, "ADMIN", null, orgId);
            em.createNativeQuery("INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, "
                            + "created_at) VALUES (:t, :o, 'ACTIVE', NOW(), NOW())")
                    .setParameter("t", teamId).setParameter("o", orgId).executeUpdate();
            Long orgChannel = channel(ChannelType.ORG_PUBLIC, null, orgId, "名無し組織部屋");
            channelMember(orgChannel, orgAdmin, ChannelMemberRole.OWNER);
            channelMember(orgChannel, memberId, ChannelMemberRole.MEMBER);
            Long m = message(orgChannel, memberId, "配下チーム在籍者の発言");
            flushClear();
            String url = "/api/v1/chat/channels/" + orgChannel + "/messages?limit=50";
            assertNamed(find(objectMapper.readTree(raw(get(url), orgAdmin, 200)).path("data"), m), memberId);

            leave(memberId, "TEAM", teamId);
            flushClear();
            assertAnonymous(find(objectMapper.readTree(raw(get(url), orgAdmin, 200)).path("data"), m));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private JsonNode messages(Long viewer) throws Exception {
        return objectMapper.readTree(raw(get("/api/v1/chat/channels/" + channelId + "/messages?limit=50"),
                viewer, 200)).path("data");
    }

    private String raw(MockHttpServletRequestBuilder request, Long viewer, int expectedStatus) throws Exception {
        as(viewer);
        MockHttpServletResponse res = mockMvc.perform(request).andReturn().getResponse();
        String body = res.getContentAsString(StandardCharsets.UTF_8);
        assertThat(res.getStatus()).as("応答: %s", body).isEqualTo(expectedStatus);
        return body;
    }

    private JsonNode summarize(MockHttpServletRequestBuilder request, Long viewer) throws Exception {
        as(viewer);
        MockHttpServletResponse res = mockMvc.perform(request).andReturn().getResponse();
        String body = res.getContentAsString(StandardCharsets.UTF_8);
        JsonNode root = body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
        var node = objectMapper.createObjectNode();
        node.put("status", res.getStatus());
        node.put("code", root.path("error").path("code").asText(null));
        node.put("message", root.path("error").path("message").asText(null));
        return node;
    }

    private void as(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private void assertAnonymous(JsonNode msg) {
        assertThat(msg.isMissingNode()).isFalse();
        assertThat(absent(msg.path("senderId"))).as("senderId は null: %s", msg).isTrue();
        JsonNode sender = msg.path("sender");
        assertThat(sender.path("anonymous").asBoolean(false)).as("sender.anonymous=true: %s", msg).isTrue();
        assertThat(absent(sender.path("id"))).as("sender.id は null").isTrue();
        assertThat(absent(sender.path("displayName"))).as("sender.displayName は null（「ユーザー」直書きを返さない）")
                .isTrue();
        assertThat(absent(sender.path("avatarUrl"))).isTrue();
    }

    private void assertNamed(JsonNode msg, Long userId) {
        assertThat(msg.path("senderId").asLong()).isEqualTo(userId);
        JsonNode sender = msg.path("sender");
        assertThat(sender.path("anonymous").isBoolean()).as("在籍の行も anonymous=false を明示: %s", msg).isTrue();
        assertThat(sender.path("anonymous").asBoolean()).isFalse();
        assertThat(sender.path("id").asLong()).isEqualTo(userId);
        assertThat(sender.path("displayName").asText()).isEqualTo(name(userId));
    }

    private static List<String> texts(JsonNode array) {
        List<String> result = new java.util.ArrayList<>();
        array.forEach(node -> result.add(node.asText()));
        return result;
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

    private Long channel(ChannelType type, Long team, Long org, String name) {
        ChatChannelEntity entity = ChatChannelEntity.builder().channelType(type).teamId(team).organizationId(org)
                .name(name).isPrivate(false).createdBy(adminId).build();
        em.persist(entity);
        em.flush();
        return entity.getId();
    }

    private void channelMember(Long channel, Long userId, ChannelMemberRole role) {
        em.persist(ChatChannelMemberEntity.builder().channelId(channel).userId(userId).role(role).build());
        em.flush();
    }

    private Long message(Long channel, Long sender, String body) {
        ChatMessageEntity entity = ChatMessageEntity.builder().channelId(channel).senderId(sender).body(body).build();
        em.persist(entity);
        em.flush();
        return entity.getId();
    }

    private void reaction(Long messageId, Long userId) {
        em.persist(ChatMessageReactionEntity.builder().messageId(messageId).userId(userId).emoji("👍").build());
        em.flush();
    }

    private void flushClear() {
        em.flush();
        em.clear();
    }

    private String name(Long userId) {
        return "名無CH" + userId + "-" + nonce;
    }

    private Long user(String label) {
        UserEntity entity = UserEntity.builder().email("nnch-" + UUID.randomUUID() + "@example.com")
                .lastName("試練" + label).firstName("次郎").displayName("仮")
                .status(UserEntity.UserStatus.ACTIVE).isSearchable(false).locale("ja").timezone("Asia/Tokyo").build();
        em.persist(entity);
        em.flush();
        em.createNativeQuery("UPDATE users SET display_name = :n WHERE id = :id")
                .setParameter("n", name(entity.getId())).setParameter("id", entity.getId()).executeUpdate();
        return entity.getId();
    }

    private void leave(Long userId, String scopeType, Long scopeId) {
        em.createNativeQuery("UPDATE memberships SET left_at = NOW(), leave_reason = 'SELF' "
                        + "WHERE user_id = :u AND scope_type = :t AND scope_id = :s AND left_at IS NULL")
                .setParameter("u", userId).setParameter("t", scopeType).setParameter("s", scopeId).executeUpdate();
    }

    private Long insertTeam(String name) {
        String slug = "nnc-" + UUID.randomUUID().toString().substring(0, 12);
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, :slug, NOW(), NOW())")
                .setParameter("name", name).setParameter("slug", slug).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }

    private Long insertOrganization(String name) {
        String slug = "nnco-" + UUID.randomUUID().toString().substring(0, 12);
        em.createNativeQuery("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, created_at, updated_at) "
                        + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, :slug, NOW(), NOW())")
                .setParameter("name", name).setParameter("slug", slug).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }
}
