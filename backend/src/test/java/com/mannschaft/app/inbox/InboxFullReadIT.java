package com.mannschaft.app.inbox;

import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.inbox.service.InboxAggregationService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationPriority;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationRecipientEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationStatus;
import com.mannschaft.app.notification.confirmable.entity.UnconfirmedVisibility;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-270101-0901: 受信箱が「新しい N 件だけを取ってから絞る」ために古い項目を取りこぼす不具合の受け入れテスト
 * （実 MySQL・実 Bean。画面と同じ HTTP API で確かめる）。
 *
 * <p>行は {@link JdbcTemplate} でコミットし、作成した利用者・チームの行だけを後始末で消す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-270101-0901: 受信箱は全件を見てから絞り込む")
class InboxFullReadIT extends AbstractMySqlIntegrationTest {

    private static final AtomicLong USER_IDS = new AtomicLong(927_010_100L);
    private static final AtomicLong SOURCE_IDS = new AtomicLong(927_010_000_000L);

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private InboxAggregationService aggregationService;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private TransactionTemplate tx;
    private long userId;
    private long otherUserId;
    private long teamId;
    private long secondTeamId;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        userId = USER_IDS.incrementAndGet();
        otherUserId = USER_IDS.incrementAndGet();
        tx.executeWithoutResult(t -> {
            MembershipTestHelper.insertActiveUser(em, userId);
            MembershipTestHelper.insertActiveUser(em, otherUserId);
        });
        teamId = team();
        secondTeamId = team();
    }

    @AfterEach
    void tearDown() {
        for (long id : List.of(userId, otherUserId)) {
            jdbc.update("DELETE FROM inbox_label_links WHERE user_id = ?", id);
            jdbc.update("DELETE FROM notification_labels WHERE user_id = ?", id);
            jdbc.update("DELETE FROM inbox_item_states WHERE user_id = ?", id);
            jdbc.update("DELETE FROM notifications WHERE user_id = ?", id);
            jdbc.update("DELETE FROM mentions WHERE mentioned_user_id = ?", id);
            jdbc.update("DELETE FROM confirmable_notification_recipients WHERE user_id = ?", id);
            jdbc.update("DELETE FROM announcement_read_status WHERE user_id = ?", id);
            jdbc.update("DELETE FROM todo_assignees WHERE user_id = ?", id);
            jdbc.update("DELETE FROM todos WHERE created_by = ?", id);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", id);
        }
        for (long id : List.of(teamId, secondTeamId)) {
            jdbc.update("DELETE FROM announcement_feeds WHERE scope_type = 'TEAM' AND scope_id = ?", id);
            jdbc.update("DELETE FROM confirmable_notifications WHERE scope_type = 'TEAM' AND scope_id = ?", id);
            jdbc.update("DELETE FROM teams WHERE id = ?", id);
        }
        for (long id : List.of(userId, otherUserId)) {
            jdbc.update("DELETE FROM users WHERE id = ?", id);
        }
    }

    // ───────── AC-1: 保管しても残りが漏れない ─────────

    @Test
    @DisplayName("AC-1: 新しい40件を保管しても、残り63件が全ページを通して漏れ・重複なく新しい順に出る")
    void 新しい40件を保管しても残りが全部出る() throws Exception {
        List<Long> ids = notifications(103, "NORMAL", 1);
        bulkArchive(ids.subList(0, 40));
        List<Long> remaining = ids.subList(40, 103);

        Listing inbox = readAll("state=INBOX");

        assertThat(inbox.sourceIds()).containsExactlyElementsOf(remaining);
        assertThat(inbox.totals()).as("どのページでも総件数は同じ").containsExactly(63L, 63L, 63L, 63L);
        assertThat(inbox.hasMores()).containsExactly(true, true, true, false);
        assertThat(readAll("state=ARCHIVED").sourceIds()).containsExactlyElementsOf(ids.subList(0, 40));
    }

    @Test
    @DisplayName("AC-1: 新しいお知らせに埋もれた古い緊急のお知らせも、先頭に出る")
    void 古い緊急のお知らせが先頭に出る() throws Exception {
        long oldUrgent = announcements(teamId, 1, "URGENT", 5_000).getFirst();
        List<Long> newer = announcements(teamId, 130, "NORMAL", 1);

        Listing inbox = readAll("state=INBOX");

        assertThat(inbox.sourceIds()).hasSize(131).startsWith(oldUrgent)
                .endsWith(newer.toArray(Long[]::new));
    }

    @Test
    @DisplayName("AC-1: 新しい確認通知に埋もれた、締切間近（24時間以内で緊急へ昇格）の古い確認通知も先頭に出る")
    void 締切間近の古い確認通知が先頭に出る() throws Exception {
        long oldUrgent = confirmables(1, 5_000, LocalDateTime.now().plusHours(5)).getFirst();
        List<Long> newer = confirmables(60, 1, null);

        Listing inbox = readAll("state=INBOX");

        assertThat(inbox.sourceIds()).hasSize(61).startsWith(oldUrgent)
                .endsWith(newer.toArray(Long[]::new));
    }

    // ───────── AC-2: 古い項目のスヌーズ・保管 ─────────

    @Test
    @DisplayName("AC-2: 150番目の古い通知をスヌーズ・保管すると、スヌーズ中・保管庫に出て、解除すると受信箱へ戻る")
    void 古い通知のスヌーズと保管() throws Exception {
        List<Long> ids = notifications(150, "NORMAL", 1);
        long snoozed = ids.get(149);
        long archived = ids.get(120);

        triage("snooze", "NOTIFICATION", snoozed);
        triage("archive", "NOTIFICATION", archived);

        assertThat(readAll("state=SNOOZED").sourceIds()).containsExactly(snoozed);
        assertThat(readAll("state=ARCHIVED").sourceIds()).containsExactly(archived);
        assertThat(readAll("state=INBOX").sourceIds()).hasSize(148).doesNotContain(snoozed, archived);

        triage("unsnooze", "NOTIFICATION", snoozed);
        triage("unarchive", "NOTIFICATION", archived);

        assertThat(readAll("state=SNOOZED").items()).isEmpty();
        assertThat(readAll("state=ARCHIVED").items()).isEmpty();
        assertThat(readAll("state=INBOX").sourceIds()).containsExactlyElementsOf(ids);
    }

    // ───────── AC-3: 絞り込み ─────────

    @Test
    @DisplayName("AC-3: 優先度・種類・ラベルで絞っても、新しい項目に埋もれた古い項目が漏れない")
    void 絞り込んでも漏れない() throws Exception {
        List<Long> normal = notifications(120, "NORMAL", 1);
        List<Long> low = notifications(45, "LOW", 1_000);
        List<Long> announcements = announcements(teamId, 45, "NORMAL", 2_000);
        UUID label = label("古いもの");
        List<Long> labeled = normal.subList(75, 120);
        labeled.forEach(id -> link(label, "NOTIFICATION", id));

        assertThat(readAll("state=INBOX&priority=LOW").sourceIds()).containsExactlyElementsOf(low);
        assertThat(readAll("state=INBOX&sourceType=ANNOUNCEMENT").sourceIds())
                .containsExactlyElementsOf(announcements);
        Listing byLabel = readAll("state=INBOX&labelId=" + label);
        assertThat(byLabel.sourceIds()).containsExactlyElementsOf(labeled);
        assertThat(byLabel.totals()).containsOnly(45L);
    }

    @Test
    @DisplayName("AC-3: 畳んだカードは、代表でないメンバーに付いたラベル・種類でも当たり、全メンバーのラベルを表示する")
    void 代表以外のメンバーのラベルと種類で当たる() throws Exception {
        long post = SOURCE_IDS.incrementAndGet();
        notifications(120, "NORMAL", 1);
        long representative = mention("TIMELINE_POST", post, 3_000, false);
        long member = notification("NORMAL", 3_001, "TIMELINE_POST", post);
        UUID onMember = label("代表以外");
        UUID onRepresentative = label("代表");
        link(onMember, "NOTIFICATION", member);
        link(onRepresentative, "MENTION", representative);

        Listing byLabel = readAll("state=INBOX&labelId=" + onMember);

        assertThat(byLabel.ids()).containsExactly("MENTION:" + representative);
        assertThat(JsonPath.<List<String>>read(byLabel.items().getFirst(), "$.labels[*].name"))
                .containsExactlyInAnyOrder("代表", "代表以外");
        assertThat(readAll("state=INBOX&sourceType=NOTIFICATION").ids())
                .contains("MENTION:" + representative).hasSize(121);
    }

    @Test
    @DisplayName("AC-3: 他人のラベル・削除したラベルで絞ると 0 件（従来どおり）")
    void 他人や削除済みのラベルでは当たらない() throws Exception {
        long id = notifications(1, "NORMAL", 1).getFirst();
        UUID deleted = label("消したラベル");
        link(deleted, "NOTIFICATION", id);
        jdbc.update("UPDATE notification_labels SET deleted_at = UTC_TIMESTAMP() WHERE id = UUID_TO_BIN(?)",
                deleted.toString());

        assertThat(readAll("state=INBOX&labelId=" + deleted).items()).isEmpty();
        assertThat(readAll("state=INBOX&labelId=" + UUID.randomUUID()).items()).isEmpty();
    }

    // ───────── AC-4: 奥の名寄せ ─────────

    @Test
    @DisplayName("AC-4: 500件より奥の相手とも畳み、状態・件数・メンバーと、一括・単独スヌーズの対象が正しい")
    void 奥の相手とも畳む() throws Exception {
        long post = SOURCE_IDS.incrementAndGet();
        long secondPost = SOURCE_IDS.incrementAndGet();
        notifications(600, "NORMAL", 1);
        long mention = mention("TIMELINE_POST", post, 10, true);
        long deep = notification("NORMAL", 9_000, "TIMELINE_POST", post);
        long secondMention = mention("TIMELINE_POST", secondPost, 11, false);
        long secondDeep = notification("NORMAL", 9_001, "TIMELINE_POST", secondPost);

        Map<String, Object> card = readAll("state=INBOX").items().stream()
                .filter(item -> item.get("id").equals("MENTION:" + mention)).findFirst().orElseThrow();

        assertThat(card.get("state")).as("既読のメンション＋未読の通知 → 未読").isEqualTo("UNREAD");
        assertThat(card.get("groupCount")).isEqualTo(2);
        assertThat(JsonPath.<List<Number>>read(card, "$.groupMembers[*].sourceId"))
                .extracting(Number::longValue).containsExactlyInAnyOrder(mention, deep);

        triage("snooze", "MENTION", mention);
        mockMvc.perform(post("/api/v1/inbox/bulk").with(user(String.valueOf(userId))).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"SNOOZE\",\"snoozedUntil\":\"" + later() + "\",\"items\":["
                                + "{\"sourceType\":\"MENTION\",\"sourceId\":" + secondMention + "}]}"))
                .andExpect(status().isOk());

        assertThat(readAll("state=SNOOZED").ids())
                .containsExactly("MENTION:" + mention, "MENTION:" + secondMention);
        assertThat(jdbc.queryForList("SELECT source_id FROM inbox_item_states WHERE user_id = ? "
                + "AND source_type = 'NOTIFICATION' AND snoozed_until IS NOT NULL", Long.class, userId))
                .as("奥の相手も一緒にスヌーズする").containsExactlyInAnyOrder(deep, secondDeep);
    }

    @Test
    @DisplayName("AC-4: 1回の上限（50件）を超える束も、画面と同じ分け方で送れば、保管・保管解除・スヌーズで束ごと片付く")
    void 上限を超える束も分けて送れば片付く() throws Exception {
        long post = SOURCE_IDS.incrementAndGet();
        for (int i = 0; i < 120; i++) {
            notification("NORMAL", i + 1, "TIMELINE_POST", post);
        }
        List<Long> members = JsonPath.<List<Number>>read(readAll("state=INBOX").items().getFirst(),
                "$.groupMembers[*].sourceId").stream().map(Number::longValue).toList();
        assertThat(members).hasSize(120);
        bulk("ARCHIVE", members.subList(0, 51)).andExpect(status().isBadRequest());

        for (String action : List.of("ARCHIVE", "UNARCHIVE")) {
            for (int from = 0; from < 120; from += 50) {
                bulk(action, members.subList(from, Math.min(from + 50, 120))).andExpect(status().isOk());
            }
            boolean archived = "ARCHIVE".equals(action);
            assertThat(total("state=ARCHIVED")).isEqualTo(archived ? 1 : 0);
            assertThat(total("state=INBOX")).isEqualTo(archived ? 0 : 1);
        }

        // スヌーズは、どの塊も束の先頭のメンバーから始める
        for (int from = 1; from < 120; from += 49) {
            List<Long> chunk = new ArrayList<>(List.of(members.getFirst()));
            chunk.addAll(members.subList(from, Math.min(from + 49, 120)));
            bulk("SNOOZE", chunk).andExpect(status().isOk());
        }
        assertThat(total("state=INBOX")).isZero();
        assertThat(total("state=SNOOZED")).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT source_id FROM inbox_item_states WHERE user_id = ? "
                + "AND snoozed_until IS NOT NULL AND snooze_notified_at IS NULL", Long.class, userId))
                .as("時刻に知らせるのは束につき 1 件").containsExactly(members.getFirst());
    }

    // ───────── AC-5: 一覧とサマリの一致 ─────────

    @Test
    @DisplayName("AC-5: 500件を超えても、受信箱・スヌーズ中・保管庫の件数と、種類別・優先度別の件数がサマリと一致する")
    void 一覧とサマリの件数が一致する() throws Exception {
        List<Long> ids = notifications(560, "NORMAL", 1);
        notifications(7, "URGENT", 20_000);
        announcements(teamId, 30, "NORMAL", 1);
        long post = SOURCE_IDS.incrementAndGet();
        mention("TIMELINE_POST", post, 30_000, false);
        notification("NORMAL", 30_001, "TIMELINE_POST", post);
        ids.subList(0, 30).forEach(id -> state(id, "archived_at", "UTC_TIMESTAMP()"));
        ids.subList(540, 560).forEach(id -> state(id, "snoozed_until", "UTC_TIMESTAMP() + INTERVAL 3 HOUR"));
        jdbc.update("UPDATE notifications SET is_read = 1 WHERE id = ?", ids.get(100));

        Map<String, Object> summary = JsonPath.read(getBody("/api/v1/inbox/summary"), "$.data");

        assertThat(count(summary, "byState", "UNREAD") + count(summary, "byState", "READ"))
                .isEqualTo(total("state=INBOX")).isEqualTo(510 + 7 + 30 + 1);
        assertThat(count(summary, "byState", "READ")).isEqualTo(1);
        assertThat(count(summary, "byState", "SNOOZED")).isEqualTo(total("state=SNOOZED")).isEqualTo(20);
        assertThat(count(summary, "byState", "ARCHIVED")).isEqualTo(total("state=ARCHIVED")).isEqualTo(30);
        for (String type : List.of("NOTIFICATION", "ANNOUNCEMENT", "MENTION")) {
            assertThat(count(summary, "bySourceType", type)).as(type)
                    .isEqualTo(total("state=ALL&sourceType=" + type));
        }
        for (String priority : List.of("URGENT", "HIGH", "NORMAL")) {
            assertThat(count(summary, "byPriority", priority)).as(priority)
                    .isEqualTo(total("state=ALL&priority=" + priority));
        }
        assertThat(readAll("state=ALL&size=100").ids()).doesNotHaveDuplicates().hasSize(598);
    }

    // ───────── AC-6: 閉鎖中 ─────────

    @Test
    @ExtendedScopeClosed
    @DisplayName("AC-6: 閉鎖中に委員会の通知を除いても、1ページ目が size まで埋まり、続きも欠けない")
    void 閉鎖中もページが埋まる() throws Exception {
        List<Long> committee = notifications(60, "NORMAL", 1);
        jdbc.update("UPDATE notifications SET scope_type = 'COMMITTEE' WHERE user_id = ?", userId);
        List<Long> team = notifications(45, "NORMAL", 1_000);

        Listing inbox = readAll("state=INBOX");

        assertThat(inbox.sourceIds()).containsExactlyElementsOf(team).doesNotContainAnyElementsOf(committee);
        assertThat(inbox.pageSizes()).containsExactly(20, 20, 5);
        assertThat(inbox.totals()).containsOnly(45L);
    }

    // ───────── AC-7: 上限 ─────────

    @Test
    @DisplayName("AC-7: 上限に達していなければ、一覧もサマリも truncated=false")
    void 上限に達していなければ知らせない() throws Exception {
        notifications(5, "NORMAL", 1);

        withMaxItems(5, () -> {
            expectTruncated("/api/v1/inbox?state=INBOX", false);
            expectTruncated("/api/v1/inbox/summary", false);
        });
    }

    @Test
    @DisplayName("AC-7: 1つの種別が上限を超えたら、一覧もサマリも truncated=true になり、上限までの項目は出る")
    void 上限を超えたら知らせる() throws Exception {
        List<Long> ids = notifications(6, "NORMAL", 1);

        withMaxItems(5, () -> {
            expectTruncated("/api/v1/inbox?state=INBOX", true);
            expectTruncated("/api/v1/inbox?state=SNOOZED", true);
            expectTruncated("/api/v1/inbox/summary", true);
            assertThat(readAll("state=INBOX").sourceIds()).containsExactlyElementsOf(ids.subList(0, 5));
        });
    }

    @Test
    @DisplayName("AC-7: お知らせの上限は、スコープごとではなく合計に効く")
    void お知らせの上限は合計() throws Exception {
        announcements(teamId, 3, "NORMAL", 1);
        announcements(secondTeamId, 3, "NORMAL", 1);

        withMaxItems(6, () -> expectTruncated("/api/v1/inbox?state=INBOX", false));
        withMaxItems(5, () -> {
            expectTruncated("/api/v1/inbox?state=INBOX", true);
            assertThat(readAll("state=INBOX").items()).hasSize(5);
        });
    }

    // ───────── AC-8: 不正なページ指定 ─────────

    @ParameterizedTest
    @ValueSource(strings = {"page=-1", "size=0", "size=-5", "size=101", "page=2147483647&size=20",
            "page=107374183&size=20"})
    @DisplayName("AC-8: 不正な page・size は 400（500 にも、空の 200 にもならない）")
    void 不正なページ指定は400(String query) throws Exception {
        mockMvc.perform(get("/api/v1/inbox?" + query).with(user(String.valueOf(userId))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("COMMON_001"));
    }

    @Test
    @DisplayName("AC-8: size=100 と、範囲の外の大きな page は 200（空のページ・続きなし）")
    void 境界のページ指定は200() throws Exception {
        notifications(3, "NORMAL", 1);

        mockMvc.perform(get("/api/v1/inbox?size=100").with(user(String.valueOf(userId))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(3));
        mockMvc.perform(get("/api/v1/inbox?page=100000&size=20").with(user(String.valueOf(userId))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(0))
                .andExpect(jsonPath("$.data.hasMore").value(false))
                .andExpect(jsonPath("$.data.totalEstimated").value(3));
    }

    // ───────── AC-9: SQL の本数と読む列 ─────────

    @Test
    @DisplayName("AC-9: 一覧・サマリの SQL の本数は、項目の件数が増えても変わらない")
    void SQLの本数は件数に比例しない() {
        seedAllSources(25, 1);
        int listBefore = capture(() -> aggregationService.getInbox(userId, "INBOX", null, null, null, 0, 20)).size();
        int summaryBefore = capture(() -> aggregationService.getSummary(userId)).size();
        seedAllSources(200, 5_000);

        assertThat(capture(() -> aggregationService.getInbox(userId, "INBOX", null, null, null, 0, 20)))
                .as("一覧").hasSize(listBefore);
        assertThat(capture(() -> aggregationService.getSummary(userId))).as("サマリ").hasSize(summaryBefore);
    }

    @Test
    @DisplayName("AC-9: サマリは題名・本文・ラベルを読まない")
    void サマリは本文とラベルを読まない() {
        seedAllSources(3, 1);

        assertThat(capture(() -> aggregationService.getSummary(userId))).isNotEmpty().allSatisfy(sql ->
                assertThat(sql.toLowerCase(Locale.ROOT)).doesNotContain("inbox_label_links", "notification_labels",
                        "content_snippet", "title_cache", "excerpt_cache", "description", ".body", ".title",
                        "n.*"));
    }

    @Test
    @DisplayName("AC-9: お知らせが1000件を超えても1件も隠れず、既読も反映される")
    void お知らせが1000件を超えても隠れない() throws Exception {
        List<Long> ids = announcements(teamId, 1_050, "NORMAL", 1);
        jdbc.update("INSERT INTO announcement_read_status (announcement_feed_id, user_id, read_at, is_proxy_confirmed) "
                + "VALUES (?, ?, UTC_TIMESTAMP(), 0)", ids.get(1_049), userId);

        Map<String, Object> summary = JsonPath.read(getBody("/api/v1/inbox/summary"), "$.data");

        assertThat(count(summary, "bySourceType", "ANNOUNCEMENT")).isEqualTo(1_050);
        assertThat(count(summary, "byState", "READ")).isEqualTo(1);
        assertThat(total("state=INBOX")).isEqualTo(1_050);
    }

    // ───────── AC-10: 見えないもの ─────────

    @Test
    @DisplayName("AC-10: 他人の通知・所属しないチームのお知らせ・抜けたチームのTODO・非公開チームの通知は、どのタブにも出ない")
    void 見えない項目は出ない() throws Exception {
        long visible = notifications(1, "NORMAL", 1).getFirst();
        insertNotification(otherUserId, "NORMAL", 1, "SYSTEM", null);
        long outsideTeam = team();
        try {
            jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_id = ?", userId, outsideTeam);
            announcements(outsideTeam, 2, "NORMAL", 1);
            todo("TEAM", outsideTeam);
            insertNotification(userId, "NORMAL", 2, "SYSTEM", null);
            jdbc.update("UPDATE notifications SET scope_id = ? WHERE user_id = ? AND id <> ?",
                    outsideTeam, userId, visible);
            jdbc.update("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = ?", outsideTeam);

            assertThat(readAll("state=ALL").ids()).containsExactly("NOTIFICATION:" + visible);
            Map<String, Object> summary = JsonPath.read(getBody("/api/v1/inbox/summary"), "$.data");
            assertThat(summary.get("bySourceType")).isEqualTo(Map.of("NOTIFICATION", 1));
        } finally {
            jdbc.update("DELETE FROM announcement_feeds WHERE scope_type = 'TEAM' AND scope_id = ?", outsideTeam);
            jdbc.update("DELETE FROM teams WHERE id = ?", outsideTeam);
        }
    }

    // ───────── ヘルパー ─────────

    /** 全ページを読んだ結果。 */
    private record Listing(List<Map<String, Object>> items, List<Integer> pageSizes, List<Long> totals,
                           List<Boolean> hasMores) {
        List<String> ids() {
            return items.stream().map(item -> (String) item.get("id")).toList();
        }

        List<Long> sourceIds() {
            return items.stream().map(item -> ((Number) item.get("sourceId")).longValue()).toList();
        }
    }

    private Listing readAll(String query) throws Exception {
        Listing result = new Listing(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        for (int page = 0; page < 200; page++) {
            Map<String, Object> data = JsonPath.read(getBody("/api/v1/inbox?" + query + "&page=" + page), "$.data");
            List<Map<String, Object>> items = JsonPath.read(data, "$.items");
            result.items().addAll(items);
            result.pageSizes().add(items.size());
            result.totals().add(((Number) data.get("totalEstimated")).longValue());
            result.hasMores().add((Boolean) data.get("hasMore"));
            if (!(Boolean) data.get("hasMore")) {
                return result;
            }
        }
        throw new AssertionError("hasMore が終わらない: " + query);
    }

    private long total(String query) throws Exception {
        return ((Number) JsonPath.read(getBody("/api/v1/inbox?" + query), "$.data.totalEstimated")).longValue();
    }

    private static long count(Map<String, Object> summary, String map, String key) {
        Number value = (Number) ((Map<?, ?>) summary.get(map)).get(key);
        return value == null ? 0 : value.longValue();
    }

    private String getBody(String url) throws Exception {
        return mockMvc.perform(get(url).with(user(String.valueOf(userId)))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private void expectTruncated(String url, boolean expected) throws Exception {
        mockMvc.perform(get(url).with(user(String.valueOf(userId)))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.truncated").value(expected));
    }

    @FunctionalInterface
    private interface Action {
        void run() throws Exception;
    }

    /** ソース種別ごとの上限を小さい値に差し替えて動かし、必ず元へ戻す（専用の Spring コンテキストを増やさない）。 */
    private void withMaxItems(int max, Action action) throws Exception {
        Object original = ReflectionTestUtils.getField(aggregationService, "maxItemsPerSource");
        ReflectionTestUtils.setField(aggregationService, "maxItemsPerSource", max);
        try {
            action.run();
        } finally {
            ReflectionTestUtils.setField(aggregationService, "maxItemsPerSource", original);
        }
    }

    private List<String> capture(Runnable action) {
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            action.run();
            return capture.capturedSqls();
        }
    }

    private void seedAllSources(int count, int minutesAgo) {
        notifications(count, "NORMAL", minutesAgo);
        announcements(teamId, count, "NORMAL", minutesAgo);
        for (int i = 0; i < count; i++) {
            mention("TIMELINE_COMMENT", SOURCE_IDS.incrementAndGet(), minutesAgo + i, false);
            todo("TEAM", teamId);
        }
        confirmables(Math.min(count, 30), minutesAgo, null);
    }

    private void triage(String action, String sourceType, long id) throws Exception {
        String until = "snooze".equals(action) ? ",\"snoozedUntil\":\"" + later() + "\"" : "";
        mockMvc.perform(post("/api/v1/inbox/" + action).with(user(String.valueOf(userId))).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sourceType\":\"" + sourceType + "\",\"sourceId\":" + id + until + "}"))
                .andExpect(status().isOk());
    }

    private void bulkArchive(List<Long> ids) throws Exception {
        bulk("ARCHIVE", ids).andExpect(status().isOk()).andExpect(jsonPath("$.data.processed").value(ids.size()));
    }

    private ResultActions bulk(String action, List<Long> notificationIds) throws Exception {
        String items = String.join(",", notificationIds.stream()
                .map(id -> "{\"sourceType\":\"NOTIFICATION\",\"sourceId\":" + id + "}").toList());
        String until = "SNOOZE".equals(action) ? ",\"snoozedUntil\":\"" + later() + "\"" : "";
        return mockMvc.perform(post("/api/v1/inbox/bulk").with(user(String.valueOf(userId))).with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"action\":\"" + action + "\"" + until + ",\"items\":[" + items + "]}"));
    }

    private static Instant later() {
        return Instant.now().plus(Duration.ofHours(3));
    }

    private long team() {
        String slug = "ifr-" + UUID.randomUUID().toString().substring(0, 16);
        jdbc.update("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, created_at, "
                + "updated_at) VALUES ('受信箱全件試練', 'PUBLIC', 1, 0, 0, ?, NOW(), NOW())", slug);
        Long id = jdbc.queryForObject("SELECT id FROM teams WHERE slug = ?", Long.class, slug);
        tx.executeWithoutResult(t ->
                MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, id, RoleKind.MEMBER));
        return id;
    }

    /** {@code minutesAgo} 分前から 1 分ずつ古くなる通知を作り、新しい順の ID を返す。 */
    private List<Long> notifications(int count, String priority, int minutesAgo) {
        jdbc.batchUpdate("INSERT INTO notifications (user_id, notification_type, priority, title, body, source_type, "
                        + "scope_type, scope_id, is_read, created_at) VALUES (?, 'INBOX_FULL_READ_IT', ?, '題名', '本文', "
                        + "'SYSTEM', 'TEAM', ?, 0, UTC_TIMESTAMP() - INTERVAL ? MINUTE)",
                IntStream.range(0, count).mapToObj(i -> new Object[] {userId, priority, teamId, minutesAgo + i})
                        .toList());
        return latestIds("notifications", "user_id", userId, count);
    }

    private long notification(String priority, int minutesAgo, String sourceType, Long sourceId) {
        return insertNotification(userId, priority, minutesAgo, sourceType, sourceId);
    }

    private long insertNotification(long owner, String priority, int minutesAgo, String sourceType, Long sourceId) {
        jdbc.update("INSERT INTO notifications (user_id, notification_type, priority, title, body, source_type, "
                        + "source_id, scope_type, scope_id, is_read, created_at) VALUES (?, 'INBOX_FULL_READ_IT', ?, "
                        + "'題名', '本文', ?, ?, 'TEAM', ?, 0, UTC_TIMESTAMP() - INTERVAL ? MINUTE)",
                owner, priority, sourceType, sourceId, teamId, minutesAgo);
        return latestIds("notifications", "user_id", owner, 1).getFirst();
    }

    private long mention(String targetType, long targetId, int minutesAgo, boolean read) {
        jdbc.update("INSERT INTO mentions (mentioned_user_id, mentioned_by_id, target_type, target_id, content_snippet, "
                        + "is_read, created_at) VALUES (?, ?, ?, ?, '言及', ?, UTC_TIMESTAMP() - INTERVAL ? MINUTE)",
                userId, otherUserId, targetType, targetId, read, minutesAgo);
        return latestIds("mentions", "mentioned_user_id", userId, 1).getFirst();
    }

    private List<Long> announcements(long scopeTeamId, int count, String priority, int minutesAgo) {
        jdbc.batchUpdate("INSERT INTO announcement_feeds (scope_type, scope_id, source_type, source_id, title_cache, "
                        + "excerpt_cache, priority, is_pinned, visibility, include_unassigned, is_advertisement, updated_at, "
                        + "created_at) VALUES ('TEAM', ?, 'TODO', ?, 'お知らせ', '抜粋', ?, 0, 'MEMBERS_AND_ABOVE', 0, 0, "
                        + "UTC_TIMESTAMP(), UTC_TIMESTAMP() - INTERVAL ? MINUTE)",
                IntStream.range(0, count).mapToObj(i -> new Object[] {
                        scopeTeamId, SOURCE_IDS.incrementAndGet(), priority, minutesAgo + i}).toList());
        return latestIds("announcement_feeds", "scope_id", scopeTeamId, count);
    }

    private void todo(String scopeType, long scopeId) {
        String title = "期限 " + UUID.randomUUID();
        jdbc.update("INSERT INTO todos (scope_type, scope_id, title, description, status, priority, due_date, "
                + "milestone_locked, position, depth, progress_rate, progress_manual, created_by, sort_order, "
                + "created_at, updated_at) VALUES (?, ?, ?, '説明', 'OPEN', 'MEDIUM', CURRENT_DATE, 0, 0, 0, 0, 0, ?, 0, "
                + "NOW(), NOW())", scopeType, scopeId, title, userId);
        jdbc.update("INSERT INTO todo_assignees (todo_id, user_id, created_at) SELECT id, ?, NOW() FROM todos WHERE title = ?",
                userId, title);
    }

    /** 受信者行だけの確認通知を作り、新しい順の受信者行 ID を返す。 */
    private List<Long> confirmables(int count, int minutesAgo, LocalDateTime deadline) {
        List<Long> recipientIds = new ArrayList<>();
        tx.executeWithoutResult(t -> {
            for (int i = 0; i < count; i++) {
                ConfirmableNotificationEntity parent = ConfirmableNotificationEntity.builder()
                        .scopeType(com.mannschaft.app.membership.ScopeType.TEAM).scopeId(teamId)
                        .title("確認のお願い").body("本文").priority(ConfirmableNotificationPriority.NORMAL)
                        .status(ConfirmableNotificationStatus.ACTIVE).deadlineAt(deadline)
                        .unconfirmedVisibility(UnconfirmedVisibility.CREATOR_AND_ADMIN).totalRecipientCount(1).build();
                em.persist(parent);
                ConfirmableNotificationRecipientEntity recipient = ConfirmableNotificationRecipientEntity.builder()
                        .confirmableNotification(parent).user(em.getReference(UserEntity.class, userId))
                        .confirmToken(UUID.randomUUID().toString()).isConfirmed(false).build();
                em.persist(recipient);
                em.flush();
                em.createNativeQuery("UPDATE confirmable_notifications SET created_at = UTC_TIMESTAMP() "
                                + "- INTERVAL :ago MINUTE WHERE id = :id")
                        .setParameter("ago", minutesAgo + i).setParameter("id", parent.getId()).executeUpdate();
                recipientIds.add(recipient.getId());
            }
        });
        return recipientIds;
    }

    /** 直近に入れた {@code count} 行の ID（入れた順＝新しい順）。 */
    private List<Long> latestIds(String table, String ownerColumn, long ownerId, int count) {
        return jdbc.queryForList("SELECT id FROM (SELECT id FROM " + table + " WHERE " + ownerColumn
                + " = ? ORDER BY id DESC LIMIT ?) t ORDER BY id", Long.class, ownerId, count);
    }

    private UUID label(String name) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO notification_labels (id, user_id, name, color, sort_order, created_at, updated_at) "
                + "VALUES (UUID_TO_BIN(?), ?, ?, '#112233', 0, UTC_TIMESTAMP(), UTC_TIMESTAMP())",
                id.toString(), userId, name);
        return id;
    }

    private void link(UUID label, String sourceType, long sourceId) {
        jdbc.update("INSERT INTO inbox_label_links (id, user_id, label_id, source_type, source_id, created_at) "
                + "VALUES (UUID_TO_BIN(?), ?, UUID_TO_BIN(?), ?, ?, UTC_TIMESTAMP())",
                UUID.randomUUID().toString(), userId, label.toString(), sourceType, sourceId);
    }

    private void state(long notificationId, String column, String value) {
        jdbc.update("INSERT INTO inbox_item_states (id, user_id, source_type, source_id, " + column
                + ", created_at, updated_at) VALUES (UUID_TO_BIN(?), ?, 'NOTIFICATION', ?, " + value
                + ", UTC_TIMESTAMP(), UTC_TIMESTAMP())", UUID.randomUUID().toString(), userId, notificationId);
    }
}
