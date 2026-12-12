package com.mannschaft.app.support.test.scopecontent;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-D4: ダッシュボードの親チーム上限 IT（F00 §20.9 AC-0159-23）。
 *
 * <ul>
 *   <li>チームダッシュボード・チームの統合「要対応」は、非公開チームの権限なしに部外者と同一応答（表 {@code _dashboard.yaml}）。</li>
 *   <li>個人ダッシュボードのチーム由来項目（未読スレッド・未読チャットの件数バッジ、チャットハブのチャンネル）に、
 *       非公開チームの項目が権限なしには出ない（件数にも含めない）。</li>
 *   <li>ウィジェット可視性設定は、権限なしには部外者と同じ既定値だけを返す（保存値・更新者名を返さない）。</li>
 *   <li>件数バッジの一括版は、所属チーム数に比例して問い合わせを増やさない（N+1 番人。{@link SqlIntentCounter}）。</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-D4 dashboard の親チーム上限 IT（AC-0159-23）")
class DashboardScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    private static final String CHANNEL_NAME = "上限試練のダッシュボード用チャンネル";

    @Autowired private ChatChannelRepository channelRepository;
    @Autowired private ChatChannelMemberRepository memberRepository;
    @Autowired private BulletinThreadRepository threadRepository;
    @Autowired private PlatformTransactionManager tm;
    @Autowired private com.mannschaft.app.todo.repository.TodoRepository todoRepository;
    @Autowired private com.mannschaft.app.todo.repository.TodoAssigneeRepository todoAssigneeRepository;
    @Autowired private com.mannschaft.app.timeline.repository.TimelinePostRepository timelinePostRepository;

    private static final String TEAM_POST_TEXT = "上限試練の非公開チームへの自分の投稿";
    private static final String PERSONAL_POST_TEXT = "上限試練の個人投稿";
    private final List<Long> postIds = new ArrayList<>();

    @Autowired private com.mannschaft.app.shift.repository.ShiftScheduleRepository shiftScheduleRepository;
    @Autowired private com.mannschaft.app.shift.repository.ShiftSlotRepository shiftSlotRepository;
    @Autowired private com.mannschaft.app.reservation.repository.ReservationSlotRepository reservationSlotRepository;
    @Autowired private com.mannschaft.app.reservation.repository.ReservationRepository reservationRepository;

    private static final String SHIFT_TITLE = "上限試練のチームシフト";
    private static final String RESERVATION_TITLE = "上限試練の本人予約枠";
    private final List<Long> shiftScheduleIds = new ArrayList<>();
    private final List<Long> reservationSlotIds = new ArrayList<>();

    private static final String TODO_TITLE = "上限試練のチームTODO";
    private Long todoId;

    private final List<Long> channelIds = new ArrayList<>();
    private final List<Long> extraTeamIds = new ArrayList<>();

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "_dashboard.yaml");
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        seedTeamContent(fx.teamId, fx.user(Actor.ADMIN), List.of(fx.user(Actor.MEMBER), fx.user(Actor.SUPPORTER)),
                CHANNEL_NAME);
        em.createNativeQuery("INSERT INTO dashboard_widget_role_visibility "
                        + "(scope_type, scope_id, widget_key, min_role, updated_by, created_at, updated_at) "
                        + "VALUES ('TEAM', :scopeId, 'TEAM_TODO', 'PUBLIC', :admin, NOW(), NOW())")
                .setParameter("scopeId", fx.teamId).setParameter("admin", fx.user(Actor.ADMIN)).executeUpdate();
        // チームの TODO（MEMBER と、担当行を残したまま外されたサポーターに割り当て。期限超過）
        todoId = todoRepository.save(com.mannschaft.app.todo.entity.TodoEntity.builder()
                .scopeType(com.mannschaft.app.todo.TodoScopeType.TEAM).scopeId(fx.teamId).title(TODO_TITLE)
                .dueDate(java.time.LocalDate.now().minusDays(3)).createdBy(fx.user(Actor.ADMIN)).build()).getId();
        for (Actor actor : List.of(Actor.MEMBER, Actor.SUPPORTER)) {
            todoAssigneeRepository.save(com.mannschaft.app.todo.entity.TodoAssigneeEntity.builder()
                    .todoId(todoId).userId(fx.user(actor)).assignedBy(fx.user(Actor.ADMIN)).build());
        }
    }

    /** チームに未読のスレッド 1 件とチャンネル（指定利用者のメンバー行・未読 3 件）を置く。 */
    private void seedTeamContent(Long teamId, Long author, List<Long> channelMembers, String channelName) {
        threadRepository.save(BulletinThreadEntity.builder()
                .scopeType(ScopeType.TEAM).scopeId(teamId).authorId(author)
                .title("上限試練のスレッド").body("上限試練のスレッド本文").build());
        Long channelId = channelRepository.save(ChatChannelEntity.builder()
                .channelType(ChannelType.TEAM_PUBLIC).teamId(teamId).name(channelName).createdBy(author).build())
                .getId();
        channelIds.add(channelId);
        for (Long userId : channelMembers) {
            memberRepository.save(ChatChannelMemberEntity.builder()
                    .channelId(channelId).userId(userId).unreadCount(3).build());
        }
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        List<Long> teams = new ArrayList<>(extraTeamIds);
        teams.add(fixture.teamId);
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            if (!shiftScheduleIds.isEmpty()) {
                em.createNativeQuery("DELETE FROM shift_slots WHERE schedule_id IN (:ids)")
                        .setParameter("ids", shiftScheduleIds).executeUpdate();
                em.createNativeQuery("DELETE FROM shift_schedules WHERE id IN (:ids)")
                        .setParameter("ids", shiftScheduleIds).executeUpdate();
            }
            if (!reservationSlotIds.isEmpty()) {
                em.createNativeQuery("DELETE FROM reservations WHERE reservation_slot_id IN (:ids)")
                        .setParameter("ids", reservationSlotIds).executeUpdate();
                em.createNativeQuery("DELETE FROM reservation_slots WHERE id IN (:ids)")
                        .setParameter("ids", reservationSlotIds).executeUpdate();
            }
            if (!postIds.isEmpty()) {
                em.createNativeQuery("DELETE FROM timeline_posts WHERE id IN (:ids)")
                        .setParameter("ids", postIds).executeUpdate();
            }
            if (!channelIds.isEmpty()) {
                em.createNativeQuery("DELETE FROM chat_channel_members WHERE channel_id IN (:ids)")
                        .setParameter("ids", channelIds).executeUpdate();
                em.createNativeQuery("DELETE FROM chat_channels WHERE id IN (:ids)")
                        .setParameter("ids", channelIds).executeUpdate();
            }
            em.createNativeQuery("DELETE FROM bulletin_threads WHERE scope_type = 'TEAM' AND scope_id IN (:ids)")
                    .setParameter("ids", teams).executeUpdate();
            if (todoId != null) {
                em.createNativeQuery("DELETE FROM todo_assignees WHERE todo_id = :id").setParameter("id", todoId)
                        .executeUpdate();
                em.createNativeQuery("DELETE FROM todos WHERE id = :id").setParameter("id", todoId).executeUpdate();
            }
            em.createNativeQuery("DELETE FROM dashboard_widget_role_visibility WHERE scope_type = 'TEAM' "
                    + "AND scope_id = :id").setParameter("id", fixture.teamId).executeUpdate();
            if (!extraTeamIds.isEmpty()) {
                em.createNativeQuery("DELETE FROM memberships WHERE scope_type = 'TEAM' AND scope_id IN (:ids)")
                        .setParameter("ids", extraTeamIds).executeUpdate();
                em.createNativeQuery("DELETE FROM teams WHERE id IN (:ids)")
                        .setParameter("ids", extraTeamIds).executeUpdate();
            }
        });
        channelIds.clear();
        extraTeamIds.clear();
        postIds.clear();
        shiftScheduleIds.clear();
        reservationSlotIds.clear();
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @Test
    @DisplayName("AC-0159-23: 個人ダッシュボードの未読件数バッジに、非公開チームの掲示板・チャットを権限なしには含めない")
    void 未読件数バッジに非公開チームを含めない() throws Exception {
        JsonNode member = data(perform(route("/api/v1/dashboard/unread-threads"), Actor.MEMBER));
        assertThat(member.path("total_unread_bulletin").asLong()).as("権限あり MEMBER は掲示板の未読を数える").isEqualTo(1);
        assertThat(member.path("total_unread_chat").asLong()).as("権限あり MEMBER はチャットの未読を数える").isEqualTo(3);
        JsonNode supporter = data(perform(route("/api/v1/dashboard/unread-threads"), Actor.SUPPORTER));
        assertThat(supporter.path("total_unread_bulletin").asLong()).as("在籍サポーターの掲示板未読に含めない").isZero();
        assertThat(supporter.path("total_unread_chat").asLong()).as("メンバー行を残したサポーターのチャット未読に含めない")
                .isZero();
    }

    @Test
    @DisplayName("AC-0159-23: 個人ダッシュボード一括取得の未読件数にも非公開チームを権限なしには含めない")
    void 個人ダッシュボード一括取得の未読件数に含めない() throws Exception {
        JsonNode member = data(perform(route("/api/v1/dashboard?priority=ALL"), Actor.MEMBER));
        assertThat(member.findValue("total_unread_bulletin").asLong()).as("MEMBER は掲示板の未読を数える").isEqualTo(1);
        assertThat(member.findValue("total_unread_chat").asLong()).as("MEMBER はチャットの未読を数える").isEqualTo(3);
        JsonNode supporter = data(perform(route("/api/v1/dashboard?priority=ALL"), Actor.SUPPORTER));
        assertThat(supporter.findValue("total_unread_bulletin").asLong()).as("サポーターの掲示板未読に含めない").isZero();
        assertThat(supporter.findValue("total_unread_chat").asLong()).as("サポーターのチャット未読に含めない").isZero();
    }

    @Test
    @DisplayName("AC-0159-23: チャットハブに非公開チームのチャンネルを権限なしには出さない")
    void チャットハブに非公開チームのチャンネルを出さない() throws Exception {
        Response member = perform(route("/api/v1/dashboard/chat-hub"), Actor.MEMBER);
        assertThat(member.status()).isEqualTo(200);
        assertThat(member.body()).as("権限あり MEMBER のチャットハブにはチャンネルが出る").contains(CHANNEL_NAME);
        Response supporter = perform(route("/api/v1/dashboard/chat-hub"), Actor.SUPPORTER);
        assertThat(supporter.status()).isEqualTo(200);
        assertThat(supporter.body()).as("メンバー行を残したサポーターのチャットハブに出さない").doesNotContain(CHANNEL_NAME);
        assertThat(hubTotalUnread(member)).as("権限あり MEMBER のハブの未読合計には数える").isEqualTo(3);
        assertThat(hubTotalUnread(supporter)).as("サポーターのハブの未読合計（件数バッジ）にも含めない").isZero();
    }

    private long hubTotalUnread(Response response) throws Exception {
        JsonNode summary = objectMapper.readTree(response.body()).path("data").path("summary");
        return summary.has("totalUnread") ? summary.path("totalUnread").asLong()
                : summary.path("total_unread").asLong();
    }

    @Test
    @DisplayName("AC-0159-23: ウィジェット可視性設定は権限なしに部外者と同一の既定値だけを返す（保存値を返さない）")
    void ウィジェット可視性設定は権限なしに既定値だけ() throws Exception {
        ScopeContentMatrixTable.Route settings = route("/api/v1/dashboard/team/{slug}/widget-visibility");
        Response admin = perform(settings, Actor.ADMIN);
        Response outsider = perform(settings, Actor.OUTSIDER);
        assertThat(admin.status()).isEqualTo(200);
        assertThat(outsider.status()).isEqualTo(200);
        assertThat(admin.body()).as("権限ありには保存値が返る（対照）").isNotEqualTo(outsider.body());
        for (Actor actor : List.of(Actor.SUPPORTER, Actor.GUEST, Actor.OTHER_TEAM_MEMBER, Actor.OTHER_ORG_MEMBER)) {
            Response denied = perform(settings, actor);
            assertThat(denied.status()).as("%s は 200（既定値）", actor).isEqualTo(200);
            assertThat(denied.body()).as("権限なし %s は部外者と同一の既定値", actor).isEqualTo(outsider.body());
        }
    }

    @Test
    @DisplayName("AC-0159-23: 未読件数バッジの一括版は所属チーム数に比例して問い合わせを増やさない（N+1 番人）")
    void 未読件数バッジは所属チーム数に比例しない() throws Exception {
        Long supporter = fixture.user(Actor.SUPPORTER);
        ScopeContentMatrixTable.Route unread = route("/api/v1/dashboard/unread-threads");
        perform(unread, Actor.SUPPORTER);
        int oneTeam = countStatements(unread);

        new TransactionTemplate(tm).executeWithoutResult(t -> {
            for (int i = 0; i < 5; i++) {
                String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
                Long teamId = TeamOrgFixtureHelper.insertTeam(em, "上限試練N1チーム" + suffix, "c59n-" + suffix);
                ScopeContentFixture.setTeamVisibility(em, teamId, "MEMBERS_AND_ABOVE");
                MembershipTestHelper.insertMembership(em, supporter,
                        com.mannschaft.app.membership.domain.ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
                extraTeamIds.add(teamId);
                seedTeamContent(teamId, fixture.user(Actor.ADMIN), List.of(supporter), "上限試練N1チャンネル" + i);
            }
        });
        perform(unread, Actor.SUPPORTER);
        int sixTeams = countStatements(unread);

        assertThat(sixTeams).as("所属チーム 1 → 6 でも問い合わせ本数は同じ（1 チーム=%d, 6 チーム=%d）", oneTeam, sixTeams)
                .isEqualTo(oneTeam);
        JsonNode body = data(perform(unread, Actor.SUPPORTER));
        assertThat(body.path("total_unread_chat").asLong()).as("6 チームとも非公開なのでサポーターの件数は 0").isZero();
        assertThat(body.path("total_unread_bulletin").asLong()).isZero();
    }

    @Test
    @DisplayName("AC-0159-23: 個人ダッシュボードの自分の TODO（一覧・未完了・期限超過の件数）に、非公開チームの TODO を権限なしには含めない")
    void 自分のTODOに非公開チームのTODOを含めない() throws Exception {
        for (String path : List.of("/api/v1/dashboard/todos", "/api/v1/dashboard?priority=ALL")) {
            JsonNode member = data(perform(route(path), Actor.MEMBER));
            JsonNode memberTodo = path.contains("todos") ? member : member.findValue("personal_todo") != null
                    ? member.findValue("personal_todo") : member.findValue("personalTodo");
            org.assertj.core.api.Assertions.assertThat(memberTodo.path("total_incomplete").asLong())
                    .as("%s 権限あり MEMBER には数える", path).isEqualTo(1);
            org.assertj.core.api.Assertions.assertThat(memberTodo.path("overdue_count").asLong()).isEqualTo(1);
            org.assertj.core.api.Assertions.assertThat(memberTodo.toString()).contains(TODO_TITLE);

            Response supporterResponse = perform(route(path), Actor.SUPPORTER);
            JsonNode supporter = data(supporterResponse);
            JsonNode supporterTodo = path.contains("todos") ? supporter : supporter.findValue("personal_todo") != null
                    ? supporter.findValue("personal_todo") : supporter.findValue("personalTodo");
            org.assertj.core.api.Assertions.assertThat(supporterTodo.path("total_incomplete").asLong())
                    .as("%s 担当行を残したサポーターの件数に含めない", path).isZero();
            org.assertj.core.api.Assertions.assertThat(supporterTodo.path("overdue_count").asLong()).isZero();
            org.assertj.core.api.Assertions.assertThat(supporterResponse.body()).as("%s タイトルを返さない", path)
                    .doesNotContain(TODO_TITLE);
        }
    }

    /**
     * 投稿を 1 件置き、作成日時を「現在から minutesAgo 分前」に固定する（並び順を決定的にする）。
     */
    private void insertPost(Long userId, com.mannschaft.app.timeline.PostScopeType scopeType, Long scopeId,
            String content, int minutesAgo) {
        Long id = timelinePostRepository.save(com.mannschaft.app.timeline.entity.TimelinePostEntity.builder()
                .scopeType(scopeType).scopeId(scopeId).userId(userId).content(content)
                .status(com.mannschaft.app.timeline.PostStatus.PUBLISHED).build()).getId();
        postIds.add(id);
        em.createNativeQuery("UPDATE timeline_posts SET created_at = :at WHERE id = :id")
                .setParameter("at", java.time.LocalDateTime.now().minusMinutes(minutesAgo))
                .setParameter("id", id).executeUpdate();
    }

    /** 個人投稿 5 件（古い）と、非公開チームへの投稿 1 件（最新）を置く。 */
    private void seedOwnPosts(Long userId, Long teamId) {
        for (int i = 1; i <= 5; i++) {
            insertPost(userId, com.mannschaft.app.timeline.PostScopeType.PERSONAL, userId, PERSONAL_POST_TEXT + i, 10 + i);
        }
        insertPost(userId, com.mannschaft.app.timeline.PostScopeType.TEAM, teamId, TEAM_POST_TEXT, 1);
    }

    private static JsonNode myPostItems(String path, JsonNode data) {
        if (path.contains("my-posts")) {
            return data.path("items");
        }
        JsonNode posts = data.findValue("my_posts");
        return posts != null ? posts : data.findValue("myPosts");
    }

    @Test
    @DisplayName("AC-0159-23: 個人ダッシュボードの自分の投稿に、閲覧できなくなった非公開チームの投稿を含めない（除外後も 5 件を埋める）")
    void 自分の投稿に閲覧できなくなったチームの投稿を含めない() throws Exception {
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            for (Actor actor : List.of(Actor.MEMBER, Actor.SUPPORTER, Actor.OTHER_TEAM_MEMBER)) {
                seedOwnPosts(fixture.user(actor), fixture.teamId);
            }
        });
        for (String path : List.of("/api/v1/dashboard/my-posts?limit=5", "/api/v1/dashboard?priority=ALL")) {
            Response memberResponse = perform(route(path), Actor.MEMBER);
            JsonNode memberItems = myPostItems(path, data(memberResponse));
            assertThat(memberItems.size()).as("%s 権限あり MEMBER は 5 件", path).isEqualTo(5);
            assertThat(memberResponse.body()).as("%s 権限あり MEMBER には非公開チームへの自分の投稿が出る（対照）", path)
                    .contains(TEAM_POST_TEXT);

            // SUPPORTER: 非公開チームに在籍するが上限を越える / OTHER_TEAM_MEMBER: 非公開チームから外された投稿者
            for (Actor actor : List.of(Actor.SUPPORTER, Actor.OTHER_TEAM_MEMBER)) {
                Response response = perform(route(path), actor);
                JsonNode items = myPostItems(path, data(response));
                assertThat(response.body()).as("%s %s に閲覧できないチームの投稿を返さない", path, actor)
                        .doesNotContain(TEAM_POST_TEXT);
                assertThat(items.size()).as("%s %s は除外後も個人投稿で 5 件を埋める", path, actor).isEqualTo(5);
            }
        }
    }

    @Test
    @DisplayName("AC-0159-23: 自分の投稿の除外は投稿したチーム数に比例して問い合わせを増やさない（N+1 番人）")
    void 自分の投稿の除外は投稿したチーム数に比例しない() throws Exception {
        Long supporter = fixture.user(Actor.SUPPORTER);
        ScopeContentMatrixTable.Route myPosts = route("/api/v1/dashboard/my-posts?limit=5");
        new TransactionTemplate(tm).executeWithoutResult(t -> seedOwnPosts(supporter, fixture.teamId));
        perform(myPosts, Actor.SUPPORTER);
        int oneTeam = countStatements(myPosts);

        new TransactionTemplate(tm).executeWithoutResult(t -> {
            for (int i = 0; i < 5; i++) {
                String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
                Long teamId = TeamOrgFixtureHelper.insertTeam(em, "上限試練投稿N1チーム" + suffix, "c59p-" + suffix);
                ScopeContentFixture.setTeamVisibility(em, teamId, "MEMBERS_AND_ABOVE");
                MembershipTestHelper.insertMembership(em, supporter,
                        com.mannschaft.app.membership.domain.ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
                extraTeamIds.add(teamId);
                insertPost(supporter, com.mannschaft.app.timeline.PostScopeType.TEAM, teamId, TEAM_POST_TEXT, 2 + i);
            }
        });
        perform(myPosts, Actor.SUPPORTER);
        int sixTeams = countStatements(myPosts);

        assertThat(sixTeams).as("投稿したチーム 1 → 6 でも問い合わせ本数は同じ（1 チーム=%d, 6 チーム=%d）", oneTeam, sixTeams)
                .isEqualTo(oneTeam);
        Response response = perform(myPosts, Actor.SUPPORTER);
        assertThat(response.body()).doesNotContain(TEAM_POST_TEXT);
        assertThat(data(response).path("items").size()).isEqualTo(5);
    }

    /** 公開済みのシフト表 1 つと、明日の枠（指定利用者に割り当て）を置く。 */
    private void insertShift(Long teamId, List<Long> assignees) {
        java.time.LocalDate tomorrow = java.time.LocalDate.now().plusDays(1);
        Long scheduleId = shiftScheduleRepository.save(com.mannschaft.app.shift.entity.ShiftScheduleEntity.builder()
                .teamId(teamId).title(SHIFT_TITLE).startDate(tomorrow).endDate(tomorrow.plusDays(6))
                .status(com.mannschaft.app.shift.ShiftScheduleStatus.PUBLISHED)
                .publishedAt(java.time.LocalDateTime.now()).createdBy(fixture.user(Actor.ADMIN)).build()).getId();
        shiftScheduleIds.add(scheduleId);
        shiftSlotRepository.save(com.mannschaft.app.shift.entity.ShiftSlotEntity.builder()
                .scheduleId(scheduleId).slotDate(tomorrow)
                .startTime(java.time.LocalTime.of(9, 0)).endTime(java.time.LocalTime.of(17, 0))
                .assignedUserIds(assignees.toString().replace(" ", "")).build());
    }

    /** 本人が申し込んだ予約（明日・確定）を置く。 */
    private void insertReservation(Long teamId, Long userId) {
        java.time.LocalDate tomorrow = java.time.LocalDate.now().plusDays(1);
        Long slotId = reservationSlotRepository.save(com.mannschaft.app.reservation.entity.ReservationSlotEntity.builder()
                .teamId(teamId).title(RESERVATION_TITLE).slotDate(tomorrow).endDate(tomorrow)
                .startTime(java.time.LocalTime.of(13, 0)).endTime(java.time.LocalTime.of(14, 0))
                .capacity(5).bookedCount(1).slotStatus(com.mannschaft.app.reservation.SlotStatus.AVAILABLE).build())
                .getId();
        reservationSlotIds.add(slotId);
        reservationRepository.save(com.mannschaft.app.reservation.entity.ReservationEntity.builder()
                .teamId(teamId).userId(userId).lineId(1L).reservationSlotId(slotId)
                .status(com.mannschaft.app.reservation.ReservationStatus.CONFIRMED)
                .bookedAt(java.time.LocalDateTime.now()).isGroupPrimary(true).build());
    }

    @Test
    @DisplayName("AC-0159-23: 直近予定のシフト（チームが本人に割り当てた勤務）は権限なしには出さず、本人の予約はどちらでも残す")
    void 直近予定のシフトは権限なしに出さず予約は残す() throws Exception {
        Long member = fixture.user(Actor.MEMBER);
        Long supporter = fixture.user(Actor.SUPPORTER);
        Long removed = fixture.user(Actor.OTHER_TEAM_MEMBER);
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            insertShift(fixture.teamId, List.of(member, supporter, removed));
            for (Long userId : List.of(member, supporter, removed)) {
                insertReservation(fixture.teamId, userId);
            }
        });
        ScopeContentMatrixTable.Route upcoming = route("/api/v1/dashboard/upcoming-events");

        Response memberResponse = perform(upcoming, Actor.MEMBER);
        assertThat(memberResponse.status()).isEqualTo(200);
        assertThat(memberResponse.body()).as("権限あり MEMBER にはシフトが残る").contains(SHIFT_TITLE);
        assertThat(memberResponse.body()).as("権限あり MEMBER の予約も残る").contains(RESERVATION_TITLE);

        // SUPPORTER: 非公開チームに在籍するが上限を越える / OTHER_TEAM_MEMBER: 非公開チームから外された担当者
        for (Actor actor : List.of(Actor.SUPPORTER, Actor.OTHER_TEAM_MEMBER)) {
            Response response = perform(upcoming, actor);
            assertThat(response.status()).isEqualTo(200);
            assertThat(response.body()).as("%s にはシフトを出さない", actor).doesNotContain(SHIFT_TITLE);
            assertThat(response.body()).as("%s の本人の予約は上限の対象外で残る", actor).contains(RESERVATION_TITLE);
        }
    }

    @Test
    @DisplayName("AC-0159-23: 直近予定のシフト除外はシフトのあるチーム数に比例して問い合わせを増やさない（N+1 番人）")
    void 直近予定のシフト除外はチーム数に比例しない() throws Exception {
        Long supporter = fixture.user(Actor.SUPPORTER);
        ScopeContentMatrixTable.Route upcoming = route("/api/v1/dashboard/upcoming-events");
        new TransactionTemplate(tm).executeWithoutResult(t -> insertShift(fixture.teamId, List.of(supporter)));
        perform(upcoming, Actor.SUPPORTER);
        int oneTeam = countStatements(upcoming);

        new TransactionTemplate(tm).executeWithoutResult(t -> {
            for (int i = 0; i < 5; i++) {
                String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
                Long teamId = TeamOrgFixtureHelper.insertTeam(em, "上限試練シフトN1チーム" + suffix, "c59s-" + suffix);
                ScopeContentFixture.setTeamVisibility(em, teamId, "MEMBERS_AND_ABOVE");
                MembershipTestHelper.insertMembership(em, supporter,
                        com.mannschaft.app.membership.domain.ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
                extraTeamIds.add(teamId);
                insertShift(teamId, List.of(supporter));
            }
        });
        perform(upcoming, Actor.SUPPORTER);
        int sixTeams = countStatements(upcoming);

        assertThat(sixTeams).as("シフトのあるチーム 1 → 6 でも問い合わせ本数は同じ（1 チーム=%d, 6 チーム=%d）", oneTeam, sixTeams)
                .isEqualTo(oneTeam);
        assertThat(perform(upcoming, Actor.SUPPORTER).body()).doesNotContain(SHIFT_TITLE);
    }

    @Test
    @DisplayName("自分の投稿一覧の limit は 1 以上（0・負数はページング契約どおり 400 COMMON_001）")
    void 自分の投稿一覧のlimitは1以上() throws Exception {
        for (String limit : List.of("0", "-1")) {
            Response response = perform(route("/api/v1/dashboard/my-posts?limit=" + limit), Actor.MEMBER);
            assertThat(response.status()).as("limit=%s", limit).isEqualTo(400);
            assertThat(response.body()).as("limit=%s", limit).contains("COMMON_001");
        }
    }

    private int countStatements(ScopeContentMatrixTable.Route route) throws Exception {
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            Response response = perform(route, Actor.SUPPORTER);
            assertThat(response.status()).isEqualTo(200);
            return capture.totalCount();
        }
    }

    private JsonNode data(Response response) throws Exception {
        assertThat(response.status()).as("200: %s", response).isEqualTo(200);
        return objectMapper.readTree(response.body()).path("data");
    }

    private static ScopeContentMatrixTable.Route route(String path) {
        return new ScopeContentMatrixTable.Route("adhoc", "GET", path, Map.of(), Map.of());
    }
}
