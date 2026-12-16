package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.cms.PostPriority;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.dto.PublishRequest;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.cms.service.BlogRanchEnabledQueueFacade;
import com.mannschaft.app.schedule.AttendanceStatus;
import com.mannschaft.app.schedule.EventType;
import com.mannschaft.app.schedule.MinViewRole;
import com.mannschaft.app.schedule.ScheduleStatus;
import com.mannschaft.app.schedule.ScheduleVisibility;
import com.mannschaft.app.schedule.dto.AttendanceRequest;
import com.mannschaft.app.schedule.entity.ScheduleAttendanceEntity;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.repository.ScheduleAttendanceRepository;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import com.mannschaft.app.schedule.service.ScheduleRanchEnabledQueueFacade;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.timeline.dto.CreatePostRequest;
import com.mannschaft.app.timeline.service.TimelineRanchEnabledQueueFacade;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261201-2347 陣 A3-6: 範囲外（ranch）を閉じている間は、範囲内の源（timeline・schedule・blog）の操作で
 * 本体は保存されるが、牧場の源 outbox（witness・outbox 行）は書かれないこと。
 *
 * <p>実ゲート（{@code feature_flags} の閉鎖キー）を {@link ExtendedScopeClosed} で閉じ、各源の本番の入口
 * （{@code *RanchNativeOperationFacade}）から実行する。受付キューは既定で容量 0（無効）のため、
 * 各源とも容量を与えたキューで実 Bean の facade を組み直す（{@code *RanchEnabledQueueFacade}。
 * {@code @TestPropertySource} は構成キーが増えるので使わない）。閉鎖中に 0 行なのが「キューが無効だから」では
 * ないことを示すため、ゲート ON（既定）で同じ操作をすると witness・outbox が書かれる対照を並べる。</p>
 *
 * <p>受付は非同期なので、キューを止めて実行中の書込みの終了を待ってから行数を数える（{@link #drain}）。
 * クラスに {@code @Transactional} を付けない（facade は取引の外でだけ働くため）。作ったデータは
 * {@link #cleanUp()} で消す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261201-2347 A3-6 範囲外閉鎖中は牧場の源 outbox を書かない")
class ExtendedScopeRanchSourceCaptureClosureIT extends AbstractMySqlIntegrationTest {

    private static final String[] SOURCES = {"timeline", "schedule", "blog"};

    @Autowired private UserRepository users;
    @Autowired private ScheduleRepository schedules;
    @Autowired private ScheduleAttendanceRepository attendances;
    @Autowired private BlogPostRepository blogPosts;
    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationContext context;

    @PersistenceContext
    private EntityManager em;

    private Long owner;
    private Long teamId;
    private Long scheduleId;
    private Long attendanceId;
    private final List<Long> timelinePostIds = new ArrayList<>();
    private final List<Long> blogPostIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        String key = UUID.randomUUID().toString().substring(0, 8);
        owner = users.saveAndFlush(UserEntity.builder().email(UUID.randomUUID() + "@ranch-closure.invalid")
                .lastName("検証").firstName("本人").displayName("検証").isSearchable(false)
                .locale("ja").timezone("UTC").status(UserEntity.UserStatus.ACTIVE).build()).getId();
        // CMP-261207-0832: チーム記事を書けるのはスコープ管理者だけなので、blog の操作者はチーム ADMIN にする
        transactionTemplate.executeWithoutResult(status -> {
            teamId = TeamOrgFixtureHelper.insertTeam(em, "牧場閉鎖チーム", "ranch-closure-" + key);
            MembershipTestHelper.insertUserRole(em, owner, "ADMIN", teamId, null);
        });
        scheduleId = schedules.saveAndFlush(ScheduleEntity.builder().userId(owner).title("牧場閉鎖の予定")
                .startAt(LocalDateTime.of(2026, 10, 10, 0, 0)).eventType(EventType.OTHER)
                .visibility(ScheduleVisibility.MEMBERS_ONLY).minViewRole(MinViewRole.ANYONE)
                .status(ScheduleStatus.SCHEDULED).attendanceRequired(true).build()).getId();
        attendanceId = attendances.saveAndFlush(ScheduleAttendanceEntity.builder().scheduleId(scheduleId)
                .userId(owner).status(AttendanceStatus.UNDECIDED).build()).getId();
    }

    @AfterEach
    void cleanUp() {
        if (owner == null) return;
        for (String source : SOURCES) {
            jdbc.update("DELETE FROM " + source + "_ranch_outboxes WHERE recipient_user_id = ?", owner);
            jdbc.update("DELETE FROM " + source + "_ranch_witnesses WHERE recipient_user_id = ?", owner);
        }
        for (Long id : timelinePostIds) jdbc.update("DELETE FROM timeline_posts WHERE id = ?", id);
        for (Long id : blogPostIds) jdbc.update("DELETE FROM blog_posts WHERE id = ?", id);
        if (attendanceId != null) jdbc.update("DELETE FROM schedule_attendances WHERE id = ?", attendanceId);
        if (scheduleId != null) jdbc.update("DELETE FROM schedules WHERE id = ?", scheduleId);
        if (teamId != null) jdbc.update("DELETE FROM teams WHERE id = ?", teamId);
        jdbc.update("DELETE FROM user_roles WHERE user_id = ?", owner);
        jdbc.update("DELETE FROM users WHERE id = ?", owner);
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖中: timeline 投稿・schedule 本人出欠・blog 初公開の本体は保存され、3 源とも witness・outbox は 0 行")
    void 閉鎖中は本体だけ保存され源outboxは書かれない() throws Exception {
        runAllSources();

        assertBodiesSaved();
        for (String source : SOURCES) {
            assertThat(count(source + "_ranch_witnesses")).as("閉鎖中の " + source + " witness").isZero();
            assertThat(count(source + "_ranch_outboxes")).as("閉鎖中の " + source + " outbox").isZero();
        }
    }

    @Test
    @DisplayName("対照（ゲート ON）: 同じ操作で本体は保存され、3 源とも witness・outbox が 1 行ずつ書かれる")
    void ゲートONでは従来どおり源outboxが書かれる() throws Exception {
        runAllSources();

        assertBodiesSaved();
        for (String source : SOURCES) {
            assertThat(count(source + "_ranch_witnesses")).as("ゲート ON の " + source + " witness").isEqualTo(1);
            assertThat(count(source + "_ranch_outboxes")).as("ゲート ON の " + source + " outbox").isEqualTo(1);
        }
    }

    // ── ヘルパー ──

    /** 3 源を本番の入口（facade）から 1 回ずつ実行し、受付キューの書込みが終わるまで待つ。 */
    private void runAllSources() throws Exception {
        try (TimelineRanchEnabledQueueFacade timeline = new TimelineRanchEnabledQueueFacade(context, 4)) {
            CreatePostRequest request = new CreatePostRequest("牧場閉鎖の本文 " + UUID.randomUUID(), "PERSONAL",
                    owner.toString(), "USER", null, null, null, null, null, null, null, null);
            Long postId = timeline.facade().create(request, owner, owner, false).orElseThrow().getId();
            timelinePostIds.add(postId);
            drain(timeline);
        }
        try (ScheduleRanchEnabledQueueFacade schedule = new ScheduleRanchEnabledQueueFacade(context, 4)) {
            assertThat(schedule.facade().respond(scheduleId, owner, new AttendanceRequest("ATTENDING", null, null),
                    false, false)).as("schedule は facade の経路で処理される").isPresent();
            drain(schedule);
        }
        try (BlogRanchEnabledQueueFacade blog = new BlogRanchEnabledQueueFacade(context, 4)) {
            Long postId = seedBlogDraft();
            assertThat(blog.facade().changeStatus(postId, owner, new PublishRequest("PUBLISHED", null, null), false))
                    .as("blog は facade の経路で処理される").isPresent();
            drain(blog);
        }
    }

    private void assertBodiesSaved() {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM timeline_posts WHERE id = ?", Integer.class,
                timelinePostIds.getFirst())).as("timeline 本体").isEqualTo(1);
        assertThat(attendances.findById(attendanceId).orElseThrow().getStatus()).as("schedule 本体")
                .isEqualTo(AttendanceStatus.ATTENDING);
        assertThat(blogPosts.findById(blogPostIds.getFirst()).orElseThrow().getStatus()).as("blog 本体")
                .isEqualTo(PostStatus.PUBLISHED);
    }

    /** テスト専用キューを止め、積まれた受付（非同期の witness・outbox 書込み）がすべて終わるまで待つ。 */
    private static void drain(Object enabledQueueFacade) throws InterruptedException {
        Object queue = ReflectionTestUtils.getField(enabledQueueFacade, "queue");
        ThreadPoolExecutor executor = (ThreadPoolExecutor) ReflectionTestUtils.getField(queue, "executor");
        assertThat(executor).as("容量を与えたキューは有効").isNotNull();
        executor.shutdown();
        assertThat(executor.awaitTermination(15, TimeUnit.SECONDS)).as("受付の書込みが終わる").isTrue();
    }

    private Long seedBlogDraft() {
        BlogPostEntity saved = blogPosts.saveAndFlush(BlogPostEntity.builder()
                .teamId(teamId).authorId(owner)
                .title("牧場閉鎖の記事").slug("ranch-closure-" + UUID.randomUUID()).body("本文")
                .postType(PostType.BLOG).visibility(Visibility.PUBLIC).priority(PostPriority.NORMAL)
                .status(PostStatus.DRAFT)
                .readingTimeMinutes((short) 1)
                .build());
        blogPostIds.add(saved.getId());
        return saved.getId();
    }

    private int count(String table) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE recipient_user_id = ?",
                Integer.class, owner);
        return n == null ? 0 : n;
    }
}
