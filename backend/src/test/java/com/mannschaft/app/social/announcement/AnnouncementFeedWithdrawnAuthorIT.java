package com.mannschaft.app.social.announcement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.PaymentItemType;
import com.mannschaft.app.payment.entity.ContentPaymentGateEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.social.announcement.WithdrawnAuthorFixtures.AuthorState;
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
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.mannschaft.app.social.announcement.WithdrawnAuthorFixtures.assertUserId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261218-1643 AC-1 試練（red 先行）: チームのお知らせ一覧（{@code GET /api/v1/teams/{teamId}/announcements}）で、
 * 作者（告知の登録者 {@code authorId}）が退会者（受付中・パージ済み・ID 0）なら {@code authorId} を明示 null にする。
 * 有効・凍結は保持し、退会の取消後は元に戻る。課金 LOCKED の項目も同じ。
 *
 * <p>閲覧者は別テナントの非所属者・MEMBER・ADMIN・非所属の SYSTEM_ADMIN（SYSTEM_ADMIN は部外者と同じ応答）。
 * 実 Security フィルタ・実 MySQL を通し、認可・DB をモックしない。並び順・カーソル・未読数は不変（AC-7 の一部）。</p>
 *
 * <p>現状（red の理由）: {@code AnnouncementFeedItemDto.from} が {@code feed.getAuthorId()} をそのまま返す。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261218-1643 AC-1 チームお知らせ一覧の退会者 authorId")
class AnnouncementFeedWithdrawnAuthorIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private Long teamId;
    private Long otherTeamId;
    private Map<String, Long> viewers;

    @BeforeEach
    void setUp() {
        String key = UUID.randomUUID().toString().substring(0, 8);
        teamId = TeamOrgFixtureHelper.insertTeam(em, "退会者試練チーム", "wd1643-t-" + key);
        otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "別テナントのチーム", "wd1643-o-" + key);
        viewers = new LinkedHashMap<>();
        Long outsider = WithdrawnAuthorFixtures.saveUser(em, "wd1643-outsider-" + key);
        MembershipTestHelper.insertMembership(em, outsider, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        viewers.put("別テナント非所属", outsider);
        Long member = WithdrawnAuthorFixtures.saveUser(em, "wd1643-member-" + key);
        MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        viewers.put("MEMBER", member);
        Long admin = WithdrawnAuthorFixtures.saveUser(em, "wd1643-admin-" + key);
        MembershipTestHelper.insertMembership(em, admin, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, admin, "ADMIN", teamId, null);
        viewers.put("ADMIN", admin);
        Long sysAdmin = WithdrawnAuthorFixtures.saveUser(em, "wd1643-sysadmin-" + key);
        MembershipTestHelper.insertUserRole(em, sysAdmin, "SYSTEM_ADMIN", null, null);
        viewers.put("非所属 SYSTEM_ADMIN", sysAdmin);
        em.flush();
    }

    @Test
    @DisplayName("AC-1 受付中・パージ済み・ID 0 の作者は authorId=null（キーは残す）、有効・凍結は保持。4種の閲覧者とも同じ")
    void ac1_退会者のauthorIdは全閲覧者でnull() throws Exception {
        Map<AuthorState, Long> authors = new EnumMap<>(AuthorState.class);
        Map<Long, AuthorState> stateOfFeed = new LinkedHashMap<>();
        Long blogWriter = WithdrawnAuthorFixtures.saveUser(em, "wd1643-writer-" + UUID.randomUUID());
        for (AuthorState state : AuthorState.values()) {
            Long author = WithdrawnAuthorFixtures.author(em, state);
            authors.put(state, author);
            AnnouncementFeedEntity feed = WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.TEAM, teamId, author,
                    AnnouncementVisibility.PUBLIC, blogWriter);
            stateOfFeed.put(feed.getId(), state);
        }

        for (var viewer : viewers.entrySet()) {
            JsonNode body = list(viewer.getValue(), null);
            List<Long> ids = ids(body);
            assertThat(ids).as("%s に PUBLIC の5件が見える（可視性は不変）", viewer.getKey())
                    .containsExactlyInAnyOrderElementsOf(stateOfFeed.keySet());
            assertThat(ids).as("%s: 並び順は新着順のまま（AC-7）", viewer.getKey())
                    .isSortedAccordingTo(Comparator.reverseOrder());
            assertThat(body.path("meta").path("unreadCount").asLong()).as("%s: 未読数は不変", viewer.getKey())
                    .isEqualTo(5);
            for (JsonNode item : body.path("data")) {
                AuthorState state = stateOfFeed.get(item.path("id").asLong());
                assertUserId(item, "authorId", authors.get(state), state.isWithdrawn(),
                        viewer.getKey() + " / 作者=" + state);
            }
        }
    }

    @Test
    @DisplayName("AC-1 退会受付の取消後は authorId が元の ID に戻る（DB の作者 ID は消していない）")
    void ac1_取消後は復元() throws Exception {
        Long author = WithdrawnAuthorFixtures.author(em, AuthorState.PENDING);
        AnnouncementFeedEntity feed = WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.TEAM, teamId, author,
                AnnouncementVisibility.PUBLIC, author);
        Long member = viewers.get("MEMBER");

        assertUserId(item(list(member, null), feed.getId()), "authorId", author, true, "受付中");
        Number stored = (Number) em.createNativeQuery("SELECT author_id FROM announcement_feeds WHERE id = :id")
                .setParameter("id", feed.getId()).getSingleResult();
        assertThat(stored.longValue()).as("DB の作者 ID は孤児のまま残す（API 応答でだけ null）").isEqualTo(author);

        WithdrawnAuthorFixtures.cancelWithdrawal(em, author);
        assertUserId(item(list(member, null), feed.getId()), "authorId", author, false, "取消後");
    }

    @Test
    @DisplayName("AC-1 課金 LOCKED の項目も同じ: 退会者は authorId=null、有効な作者は保持（LOCKED の秘匿は従来どおり）")
    void ac1_LOCKEDも同じ() throws Exception {
        Long withdrawn = WithdrawnAuthorFixtures.author(em, AuthorState.PENDING);
        Long active = WithdrawnAuthorFixtures.saveUser(em, "wd1643-active-" + UUID.randomUUID());
        AnnouncementFeedEntity lockedWithdrawn = WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.TEAM, teamId,
                withdrawn, AnnouncementVisibility.PUBLIC, active);
        AnnouncementFeedEntity lockedActive = WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.TEAM, teamId,
                active, AnnouncementVisibility.PUBLIC, active);
        gate(lockedWithdrawn.getId(), active);
        gate(lockedActive.getId(), active);

        JsonNode body = list(viewers.get("MEMBER"), null);
        JsonNode w = item(body, lockedWithdrawn.getId());
        JsonNode a = item(body, lockedActive.getId());
        assertThat(w.path("accessState").asText()).as("前提: 課金 LOCKED").isEqualTo("LOCKED");
        assertThat(w.path("sourceId").isNull()).as("LOCKED の秘匿は従来どおり").isTrue();
        assertUserId(w, "authorId", withdrawn, true, "LOCKED・退会者");
        assertUserId(a, "authorId", active, false, "LOCKED・有効");
    }

    @Test
    @DisplayName("AC-1/AC-7 カーソルで2ページに分けても、各ページで退会者は null・並び順と nextCursor/hasNext は不変")
    void ac1_カーソルページでも同じ() throws Exception {
        List<Long> withdrawnFeeds = new ArrayList<>();
        List<Long> all = new ArrayList<>();
        Long active = WithdrawnAuthorFixtures.saveUser(em, "wd1643-active-" + UUID.randomUUID());
        for (int i = 0; i < 4; i++) {
            Long author = i % 2 == 0 ? WithdrawnAuthorFixtures.author(em, AuthorState.PURGED) : active;
            AnnouncementFeedEntity feed = WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.TEAM, teamId, author,
                    AnnouncementVisibility.MEMBERS_AND_ABOVE, active);
            all.add(feed.getId());
            if (i % 2 == 0) {
                withdrawnFeeds.add(feed.getId());
            }
        }
        Long member = viewers.get("MEMBER");
        JsonNode first = list(member, "2", null);
        assertThat(first.path("meta").path("hasNext").asBoolean()).isTrue();
        long cursor = first.path("meta").path("nextCursor").asLong();
        JsonNode second = list(member, "2", cursor);
        List<Long> seen = new ArrayList<>(ids(first));
        seen.addAll(ids(second));
        assertThat(seen).as("2ページで全件・新着順（AC-7）")
                .containsExactlyElementsOf(all.stream().sorted(Comparator.reverseOrder()).toList());
        for (JsonNode page : List.of(first, second)) {
            for (JsonNode item : page.path("data")) {
                boolean w = withdrawnFeeds.contains(item.path("id").asLong());
                assertUserId(item, "authorId", active, w, "ページ内の項目 " + item.path("id"));
            }
        }

        assertThat(ids(list(viewers.get("別テナント非所属"), null))).as("MEMBERS 項目は部外者に見えない（可視性不変）")
                .doesNotContainAnyElementsOf(all);
    }

    // ───────── helpers ─────────

    private void gate(Long feedId, Long createdBy) {
        PaymentItemEntity item = PaymentItemEntity.builder().teamId(teamId).name("お知らせ購読")
                .type(PaymentItemType.MONTHLY_FEE).amount(BigDecimal.valueOf(100)).build();
        em.persist(item);
        em.persist(ContentPaymentGateEntity.builder().paymentItemId(item.getId()).contentType("ANNOUNCEMENT")
                .contentId(feedId).isTitleHidden(false).createdBy(createdBy).build());
        em.flush();
    }

    private JsonNode list(Long viewer, Long cursor) throws Exception {
        return list(viewer, "10", cursor);
    }

    private JsonNode list(Long viewer, String limit, Long cursor) throws Exception {
        em.flush();
        em.clear();
        String path = "/api/v1/teams/" + teamId + "/announcements";
        var request = get(path).servletPath(path).param("limit", limit).with(user(viewer.toString()));
        if (cursor != null) {
            request = request.param("cursor", cursor.toString());
        }
        String json = mockMvc.perform(request).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(json);
    }

    private static List<Long> ids(JsonNode body) {
        List<Long> ids = new ArrayList<>();
        body.path("data").forEach(item -> ids.add(item.path("id").asLong()));
        return ids;
    }

    private static JsonNode item(JsonNode body, Long id) {
        for (JsonNode item : body.path("data")) {
            if (item.path("id").asLong() == id) {
                return item;
            }
        }
        throw new AssertionError("一覧に告知 " + id + " が無い: " + body);
    }
}
