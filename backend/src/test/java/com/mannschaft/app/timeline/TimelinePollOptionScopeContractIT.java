package com.mannschaft.app.timeline;

import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.timeline.entity.TimelinePollEntity;
import com.mannschaft.app.timeline.entity.TimelinePollOptionEntity;
import com.mannschaft.app.timeline.entity.TimelinePollVoteEntity;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelinePollOptionRepository;
import com.mannschaft.app.timeline.repository.TimelinePollRepository;
import com.mannschaft.app.timeline.repository.TimelinePollVoteRepository;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261216-0923: 投票の {@code optionId} がその投稿の投票に属することの認可契約テストと、
 * 汚染検出 SQL（{@code docs/security/timeline_poll_vote_integrity.md}）の検証。
 *
 * <p>拒否時は、対象投票と別投票の双方で、選択肢カウンタ・総票数・票の行が変わらないことを固定する。</p>
 */
@DisplayName("timeline 投票の選択肢所属 認可契約テスト（CMP-261216-0923）")
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class TimelinePollOptionScopeContractIT extends AbstractMySqlIntegrationTest {

    private static final Long VOTER = 93_201L;
    private static final Long OTHER_VOTER = 93_202L;
    private static final Long TEAM_A = 71_201L;
    private static final Long TEAM_B = 71_202L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TimelinePostRepository postRepository;

    @Autowired
    private TimelinePollRepository pollRepository;

    @Autowired
    private TimelinePollOptionRepository optionRepository;

    @Autowired
    private TimelinePollVoteRepository voteRepository;

    @PersistenceContext
    private EntityManager em;

    private Poll target;
    private Poll sameTenant;
    private Poll otherTenant;

    private record Poll(Long postId, Long pollId, Long optionId) {
    }

    @BeforeEach
    void setUp() {
        MembershipTestHelper.insertActiveUser(em, VOTER);
        MembershipTestHelper.insertMembership(em, VOTER, ScopeType.TEAM, TEAM_A, RoleKind.MEMBER);
        target = createPoll(TEAM_A, false, null);
        sameTenant = createPoll(TEAM_A, false, null);
        otherTenant = createPoll(TEAM_B, false, null);
        em.flush();
    }

    private Poll createPoll(Long teamId, boolean closed, LocalDateTime expiresAt) {
        TimelinePostEntity savedPost = postRepository.save(TimelinePostEntity.builder()
                .scopeType(PostScopeType.TEAM)
                .scopeId(teamId)
                .userId(OTHER_VOTER)
                .postedAsType(PostedAsType.USER)
                .content("投票つき投稿")
                .status(PostStatus.PUBLISHED)
                .build());
        TimelinePollEntity poll = pollRepository.save(TimelinePollEntity.builder()
                .timelinePostId(savedPost.getId())
                .question("どれ？")
                .isClosed(closed)
                .expiresAt(expiresAt)
                .build());
        TimelinePollOptionEntity option = optionRepository.save(TimelinePollOptionEntity.builder()
                .timelinePollId(poll.getId())
                .optionText("赤")
                .build());
        return new Poll(savedPost.getId(), poll.getId(), option.getId());
    }

    private ResultActions vote(Long postId, String body) throws Exception {
        return mockMvc.perform(post("/api/v1/timeline/posts/{postId}/poll/vote", postId)
                .with(user(VOTER.toString()))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private static String body(Long optionId) {
        return "{\"optionId\":" + optionId + "}";
    }

    private long count(String sql, Long id) {
        em.flush();
        return ((Number) em.createNativeQuery(sql).setParameter("id", id).getSingleResult()).longValue();
    }

    private long optionCount(Poll poll) {
        return count("SELECT vote_count FROM timeline_poll_options WHERE id = :id", poll.optionId());
    }

    private long totalCount(Poll poll) {
        return count("SELECT total_vote_count FROM timeline_polls WHERE id = :id", poll.pollId());
    }

    private long voteRows(Poll poll) {
        return count("SELECT COUNT(*) FROM timeline_poll_votes WHERE timeline_poll_id = :id", poll.pollId());
    }

    private long voteRowsByOption(Poll poll) {
        return count("SELECT COUNT(*) FROM timeline_poll_votes WHERE timeline_poll_option_id = :id", poll.optionId());
    }

    private void assertUntouched(Poll... polls) {
        for (Poll poll : polls) {
            assertThat(optionCount(poll)).isZero();
            assertThat(totalCount(poll)).isZero();
            assertThat(voteRows(poll)).isZero();
            assertThat(voteRowsByOption(poll)).isZero();
        }
    }

    @Nested
    @DisplayName("AC-12/13: 所属しない optionId")
    class ForeignOption {

        @Test
        @DisplayName("同テナントの他投票の選択肢は 404 POLL_NOT_FOUND で何も変わらない")
        void 同テナントの他投票の選択肢は拒否() throws Exception {
            vote(target.postId(), body(sameTenant.optionId()))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("TIMELINE_010"));

            assertUntouched(target, sameTenant, otherTenant);
        }

        @Test
        @DisplayName("他テナントの投票の選択肢は 404 POLL_NOT_FOUND で何も変わらない")
        void 他テナントの選択肢は拒否() throws Exception {
            vote(target.postId(), body(otherTenant.optionId()))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("TIMELINE_010"));

            assertUntouched(target, sameTenant, otherTenant);
        }

        @ParameterizedTest
        @ValueSource(longs = {Long.MAX_VALUE, 0L, -1L})
        @DisplayName("不在・0・負数の optionId も同じ 404")
        void 不在の選択肢は拒否(long optionId) throws Exception {
            vote(target.postId(), body(optionId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("TIMELINE_010"));

            assertUntouched(target, sameTenant, otherTenant);
        }

        @ParameterizedTest
        @ValueSource(strings = {"{}", "{\"optionId\":null}"})
        @DisplayName("optionId の欠落・null は 400")
        void 欠落とnullは400(String requestBody) throws Exception {
            vote(target.postId(), requestBody).andExpect(status().isBadRequest());

            assertUntouched(target, sameTenant, otherTenant);
        }
    }

    @Nested
    @DisplayName("AC-12: 終了・期限切れ・投票済みの判定は optionId より先（現行どおり）")
    class Precedence {

        @Test
        @DisplayName("終了済みは 409 TIMELINE_013")
        void 終了済みが先() throws Exception {
            Poll closed = createPoll(TEAM_A, true, null);

            vote(closed.postId(), body(otherTenant.optionId()))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("TIMELINE_013"));

            assertUntouched(closed, otherTenant);
        }

        @Test
        @DisplayName("期限切れは 409 TIMELINE_012")
        void 期限切れが先() throws Exception {
            Poll expired = createPoll(TEAM_A, false, LocalDateTime.now().minusDays(1));

            vote(expired.postId(), body(otherTenant.optionId()))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("TIMELINE_012"));

            assertUntouched(expired, otherTenant);
        }

        @Test
        @DisplayName("投票済みは 409 TIMELINE_011")
        void 投票済みが先() throws Exception {
            vote(target.postId(), body(target.optionId())).andExpect(status().isOk());

            vote(target.postId(), body(otherTenant.optionId()))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("TIMELINE_011"));

            assertUntouched(otherTenant);
        }
    }

    @Nested
    @DisplayName("AC-13: 正常投票と二重投票")
    class ValidVote {

        @Test
        @DisplayName("票0件からの投票で票行・選択肢カウンタ・総票数が各1増え、二重投票は 409 で不変")
        void 正常投票と二重投票() throws Exception {
            assertUntouched(target);

            vote(target.postId(), body(target.optionId())).andExpect(status().isOk());

            assertThat(optionCount(target)).isEqualTo(1);
            assertThat(totalCount(target)).isEqualTo(1);
            assertThat(voteRows(target)).isEqualTo(1);

            vote(target.postId(), body(target.optionId()))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("TIMELINE_011"));

            assertThat(optionCount(target)).isEqualTo(1);
            assertThat(totalCount(target)).isEqualTo(1);
            assertThat(voteRows(target)).isEqualTo(1);
            assertUntouched(sameTenant, otherTenant);
        }
    }

    @Nested
    @DisplayName("AC-14: 汚染検出 SQL（docs/security/timeline_poll_vote_integrity.md）")
    class IntegritySql {

        private static final Path DOC = Path.of("../docs/security/timeline_poll_vote_integrity.md");

        private Map<String, String> queries() throws IOException {
            String markdown = Files.readString(DOC, StandardCharsets.UTF_8).replace("\r\n", "\n");
            Matcher matcher = Pattern.compile("```sql\n-- name: (\\w+)\n(.*?)\n```", Pattern.DOTALL)
                    .matcher(markdown);
            Map<String, String> queries = new LinkedHashMap<>();
            while (matcher.find()) {
                String sql = matcher.group(2).replaceAll("(?m)^--.*$", "").strip();
                queries.put(matcher.group(1), sql.substring(0, sql.length() - 1));
            }
            assertThat(queries).containsOnlyKeys(
                    "cross_poll_votes", "option_count_mismatch", "poll_total_mismatch");
            return queries;
        }

        /** 各 SQL の先頭列（票 ID・選択肢 ID・投票 ID）を返す。 */
        private List<Long> detectedIds(String name) throws IOException {
            em.flush();
            List<?> rows = em.createNativeQuery(queries().get(name)).getResultList();
            return rows.stream().map(row -> ((Number) ((Object[]) row)[0]).longValue()).toList();
        }

        @Test
        @DisplayName("正常な投票では 3 本とも対象の fixture を検出しない")
        void 正常は0件() throws Exception {
            vote(target.postId(), body(target.optionId())).andExpect(status().isOk());

            assertThat(detectedIds("cross_poll_votes")).isEmpty();
            assertThat(detectedIds("option_count_mismatch"))
                    .doesNotContain(target.optionId(), sameTenant.optionId(), otherTenant.optionId());
            assertThat(detectedIds("poll_total_mismatch"))
                    .doesNotContain(target.pollId(), sameTenant.pollId(), otherTenant.pollId());
        }

        @Test
        @DisplayName("欠陥が残した形（所属の食い違う票と増えた他投票のカウンタ）を検出する")
        void 汚染を検出する() throws Exception {
            TimelinePollVoteEntity polluted = voteRepository.save(TimelinePollVoteEntity.builder()
                    .timelinePollId(target.pollId())
                    .timelinePollOptionId(otherTenant.optionId())
                    .userId(VOTER)
                    .build());
            optionRepository.findById(otherTenant.optionId()).orElseThrow().incrementVoteCount();
            pollRepository.findById(target.pollId()).orElseThrow().incrementVoteCount();

            assertThat(detectedIds("cross_poll_votes")).containsExactly(polluted.getId());
            assertThat(detectedIds("option_count_mismatch"))
                    .contains(otherTenant.optionId())
                    .doesNotContain(target.optionId(), sameTenant.optionId());
            // 総票数は票の行数と一致したままになる（起点の SQL でしか分からない）。
            assertThat(detectedIds("poll_total_mismatch"))
                    .doesNotContain(target.pollId(), otherTenant.pollId());
        }

        @Test
        @DisplayName("票の行が無いのに増えた総票数・選択肢カウンタを検出する")
        void 行数との不一致を検出する() throws Exception {
            optionRepository.findById(sameTenant.optionId()).orElseThrow().incrementVoteCount();
            pollRepository.findById(sameTenant.pollId()).orElseThrow().incrementVoteCount();

            assertThat(detectedIds("cross_poll_votes")).isEmpty();
            assertThat(detectedIds("option_count_mismatch")).contains(sameTenant.optionId());
            assertThat(detectedIds("poll_total_mismatch")).contains(sameTenant.pollId());
        }
    }
}
