package com.mannschaft.app.timeline;

import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.timeline.entity.TimelinePollEntity;
import com.mannschaft.app.timeline.entity.TimelinePollOptionEntity;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelinePollOptionRepository;
import com.mannschaft.app.timeline.repository.TimelinePollRepository;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import com.mannschaft.app.timeline.service.TimelinePollService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-261216-0923 AC-30: 票行の保存後、カウンタ更新の途中で失敗したら、票行と両カウンタが戻ることを固定する。
 *
 * <p>ロールバックを DB で観測するためにテスト側トランザクションを張らず、失敗はトリガで DB に起こさせる
 * （対象の行だけに効き、後始末で撤去する）。投稿は PUBLIC にして所属の fixture を不要にしている。</p>
 */
@DisplayName("timeline 投票の途中失敗ロールバック（CMP-261216-0923 AC-30）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class TimelinePollVoteAtomicityIT extends AbstractMySqlIntegrationTest {

    private static final Long VOTER = 93_211L;
    private static final String TRIGGER = "trg_cmp261216_0923_fail_counter";

    @Autowired
    private TimelinePollService pollService;

    @Autowired
    private TimelinePostRepository postRepository;

    @Autowired
    private TimelinePollRepository pollRepository;

    @Autowired
    private TimelinePollOptionRepository optionRepository;

    @Autowired
    private JdbcTemplate jdbc;

    private Long postId;
    private Long pollId;
    private Long optionId;

    @BeforeEach
    void setUp() {
        postId = postRepository.saveAndFlush(TimelinePostEntity.builder()
                .scopeType(PostScopeType.PUBLIC)
                .scopeId(0L)
                .userId(VOTER)
                .postedAsType(PostedAsType.USER)
                .content("途中失敗の投票")
                .status(PostStatus.PUBLISHED)
                .build()).getId();
        pollId = pollRepository.saveAndFlush(TimelinePollEntity.builder()
                .timelinePostId(postId)
                .question("どれ？")
                .build()).getId();
        optionId = optionRepository.saveAndFlush(TimelinePollOptionEntity.builder()
                .timelinePollId(pollId)
                .optionText("赤")
                .build()).getId();
    }

    @AfterEach
    void tearDown() {
        jdbc.execute("DROP TRIGGER IF EXISTS " + TRIGGER);
        jdbc.update("DELETE FROM timeline_poll_votes WHERE timeline_poll_id = ?", pollId);
        jdbc.update("DELETE FROM timeline_poll_options WHERE timeline_poll_id = ?", pollId);
        jdbc.update("DELETE FROM timeline_polls WHERE id = ?", pollId);
        jdbc.update("DELETE FROM timeline_posts WHERE id = ?", postId);
    }

    @ParameterizedTest
    @ValueSource(strings = {"timeline_polls", "timeline_poll_options"})
    @DisplayName("AC-30: どちらのカウンタ更新で失敗しても、票行と両カウンタがロールバックされる")
    void カウンタ更新の失敗は全体を戻す(String table) {
        Long rowId = table.equals("timeline_polls") ? pollId : optionId;
        jdbc.execute("CREATE TRIGGER " + TRIGGER + " BEFORE UPDATE ON " + table + " FOR EACH ROW "
                + "BEGIN IF NEW.id = " + rowId + " THEN "
                + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'injected counter failure'; "
                + "END IF; END");

        assertThatThrownBy(() -> pollService.vote(postId, optionId, VOTER))
                .hasStackTraceContaining("injected counter failure");

        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM timeline_poll_votes WHERE timeline_poll_id = ?", Long.class, pollId)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT total_vote_count FROM timeline_polls WHERE id = ?", Long.class, pollId)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT vote_count FROM timeline_poll_options WHERE id = ?", Long.class, optionId)).isZero();
    }
}
