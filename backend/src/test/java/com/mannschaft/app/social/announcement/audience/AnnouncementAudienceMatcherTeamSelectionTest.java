package com.mannschaft.app.social.announcement.audience;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mannschaft.app.organization.teamgroup.service.OrgTeamGroupService;
import com.mannschaft.app.social.announcement.AnnouncementFeedEntity;
import com.mannschaft.app.social.announcement.AnnouncementFeedGroupSnapshotRepository;
import com.mannschaft.app.social.announcement.AnnouncementFeedQueryRepository;
import com.mannschaft.app.social.announcement.AnnouncementFeedRepository;
import com.mannschaft.app.social.announcement.AnnouncementScopeType;
import com.mannschaft.app.social.announcement.AnnouncementSourceType;
import com.mannschaft.app.team.service.TeamOrgMembershipQueryService;
import com.mannschaft.app.team.service.TeamOrgMembershipQueryService.ActiveTeamGroupAssignment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;

/**
 * CMP-261231-1134（CMP-261020-1559 から分離）試練: 「チームを選ぶ」（{@code target_team_ids}）の照合を厳密な JSON の解析にする。
 *
 * <p>旧実装 {@code teamSelected} は文字列の正規表現 {@code [\[,]<id>[,\]]} で照合するため、MySQL の JSON 列が
 * 正規化して返す {@code [1, 3]}（カンマの後に空白。AC-B0 で実測）の 2 番目以降を取りこぼし、
 * 不正な保存値（入れ子・混在・後続の値など）では過剰に一致しうる。</p>
 *
 * <p>判定表（陣立て書 AC-B3・B4・B4b・B10）:</p>
 * <ul>
 *   <li>受ける要素: JSON の整数型で正・long の範囲、または {@code Long.toString()} の正準形の文字列</li>
 *   <li>不正な配列（要素が1つでも不正・配列でない・後続の値がある）: どの候補チームにも一致しない。
 *       {@link AnnouncementAudienceMatcher#isAudienceRestricted} は「制限あり」のまま、グループ宛て・全チーム宛てに転じない。WARN を残す</li>
 *   <li>SQL の NULL・JSON の null・空白は「チームを選ぶ」ではない（今の意味）。{@code []} は一致なし</li>
 *   <li>解析は告知1件につき1回（{@code matchingPairs} の二重ループの内側で解析しない）</li>
 * </ul>
 */
@DisplayName("CMP-261231-1134 AC-B3/B4/B4b/B10 チームを選ぶの厳密な照合")
class AnnouncementAudienceMatcherTeamSelectionTest {

    private static final Long ORG_ID = 20L;
    private static final long MAX = Long.MAX_VALUE;

    private ListAppender<ILoggingEvent> appender;
    private Logger matcherLogger;

    @BeforeEach
    void attachAppender() {
        matcherLogger = (Logger) LoggerFactory.getLogger(AnnouncementAudienceMatcher.class);
        appender = new ListAppender<>();
        appender.start();
        matcherLogger.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        matcherLogger.detachAppender(appender);
        appender.stop();
    }

    // ───────── AC-B3 正のケース ─────────

    static Stream<Object[]> positives() {
        return Stream.of(
                new Object[] {"[3]", 3L},
                new Object[] {"[1,3]", 3L},
                new Object[] {"[1, 3]", 3L},
                new Object[] {"[1, 3]", 1L},
                new Object[] {"[1, 2, 3]", 2L},
                new Object[] {"[1, 2, 3]", 3L},
                new Object[] {"[ 3 ]", 3L},
                new Object[] {"[1,\n 3]", 3L},
                new Object[] {"[\"3\"]", 3L},
                new Object[] {"[\"1\", \"3\"]", 3L},
                new Object[] {"[9223372036854775807]", MAX},
                new Object[] {"[1, 9223372036854775807]", MAX},
                new Object[] {"[\"9223372036854775807\"]", MAX});
    }

    @ParameterizedTest(name = "{0} はチーム {1} に一致する")
    @MethodSource("positives")
    @DisplayName("AC-B3 正のケース: 整数型・正・long の範囲、または正準形の文字列なら、位置や空白に依らず一致する")
    void positiveCasesMatch(String stored, Long teamId) {
        AnnouncementFeedEntity feed = teamFeed(1L, stored);

        assertThat(judge(feed, teamId)).as("保存値 %s はチーム %d を宛先に含む", stored, teamId).isTrue();
        assertThat(AnnouncementAudienceMatcher.isAudienceRestricted(feed)).isTrue();
        assertThat(warnings()).as("正規の配列では WARN を残さない").isEmpty();
    }

    // ───────── AC-B3 負のケース（正規の配列で、数字の一部だけが重なる） ─────────

    static Stream<Object[]> nonMembers() {
        return Stream.of(
                new Object[] {"[11, 21]", 1L},
                new Object[] {"[11,21]", 1L},
                new Object[] {"[1, 21]", 2L},
                new Object[] {"[12, 3]", 1L},
                new Object[] {"[12, 3]", 2L},
                new Object[] {"[\"13\"]", 3L},
                new Object[] {"[9223372036854775807]", 922337203685477580L});
    }

    @ParameterizedTest(name = "{0} はチーム {1} に一致しない")
    @MethodSource("nonMembers")
    @DisplayName("AC-B3 負のケース: 数字の一部が重なるだけのチームには一致しない（今の実装でも正しい対照）")
    void partialDigitOverlapDoesNotMatch(String stored, Long teamId) {
        assertThat(judge(teamFeed(1L, stored), teamId)).isFalse();
    }

    // ───────── AC-B3 不正な値: 一致なし・制限ありのまま・WARN ─────────

    static Stream<String> malformed() {
        return Stream.of(
                // 不正な要素（数値）
                "[3.0]", "[3.9]", "[3e0]", "[3E0]", "[0]", "[-3]", "[9223372036854775808]",
                "[18446744073709551619]", "[true]", "[null]",
                // 入れ子・オブジェクト
                "[[3]]", "[{\"id\":3}]", "{\"3\":\"3\"}", "{\"ids\":[3]}",
                // 非正準の文字列
                "[\"03\"]", "[\"+3\"]", "[\" 3 \"]", "[\"3.0\"]", "[\"3 \"]", "[\"\"]", "[\"9223372036854775808\"]",
                "[\"-3\"]", "[\"0\"]",
                // 混在する配列（正しい要素を含んでも、配列全体を不正とする）
                "[3,3.9]", "[1,3.9]", "[\"3\",false]", "[3, null]", "[3, 99999999999999999999]", "[3,\"x\"]",
                "[3, [4]]",
                // 配列でない・壊れている・後続の値がある
                "3", "\"3\"", "true", "garbage", "[3", "[3,]", "[3] [4]", "[3],[4]");
    }

    @ParameterizedTest(name = "不正な保存値 {0}")
    @MethodSource("malformed")
    @DisplayName("AC-B3 不正な値は、どの候補チームにも一致せず、制限ありのまま（全チーム・グループ宛てに転じない）、WARN を残す")
    void malformedArraysMatchNoTeamAndStayRestricted(String stored) {
        AnnouncementFeedEntity feed = teamFeed(1L, stored);

        assertThatCode(() -> judge(feed, 3L)).as("不正な値でも例外を投げない").doesNotThrowAnyException();
        for (long team : new long[] {1L, 3L, 4L, 9L, 30L, MAX}) {
            assertThat(judge(feed, team)).as("不正な保存値 %s はチーム %d に一致しない", stored, team).isFalse();
        }
        assertThat(AnnouncementAudienceMatcher.isAudienceRestricted(feed))
                .as("不正な保存値でも「制限あり」のまま（全チーム宛てに転じない）").isTrue();
        assertThat(warnings()).as("不正な保存値 %s には WARN を残す（握りつぶさない）", stored).isNotEmpty();
    }

    @Test
    @DisplayName("AC-B3 不正なチームの指定は、グループ宛ての記録（未分類を含める・宛先グループ）があってもグループ宛てに転じない")
    void malformedTeamSelectionDoesNotFallBackToGroupAudience() {
        UUID group = UUID.randomUUID();
        AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder()
                .id(1L).scopeType(AnnouncementScopeType.ORGANIZATION).scopeId(ORG_ID)
                .sourceType(AnnouncementSourceType.BULLETIN_THREAD).sourceId(1L).titleCache("告知")
                .targetTeamIds("[[3]]").targetGroupIds("[\"" + group + "\"]").includeUnassigned(true).build();

        assertThat(AnnouncementAudienceMatcher.judgeOne(feed, 3L, group, Set.of(group), Set.of()))
                .as("現在の所属グループが宛先でも、不正なチームの指定は一致なし").isFalse();
        assertThat(AnnouncementAudienceMatcher.judgeOne(feed, 3L, null, Set.of(group), Set.of()))
                .as("未分類でも一致なし").isFalse();
        assertThat(warnings()).isNotEmpty();
    }

    // ───────── AC-B4 NULL・JSON の null・空白・空配列 ─────────

    @ParameterizedTest(name = "保存値 [{0}]")
    @NullSource
    @ValueSource(strings = {"", "  ", "null"})
    @DisplayName("AC-B4 SQL の NULL・JSON の null・空白は「チームを選ぶ」ではない（全チーム宛て。今の意味を保つ）")
    void absentSelectionIsAllTeams(String stored) {
        AnnouncementFeedEntity feed = teamFeed(1L, stored);

        assertThat(AnnouncementAudienceMatcher.isAudienceRestricted(feed)).isFalse();
        assertThat(judge(feed, 3L)).isTrue();
    }

    @Test
    @DisplayName("AC-B4 [] はどのチームにも一致しない（制限ありのまま）")
    void emptyArrayMatchesNoTeam() {
        AnnouncementFeedEntity feed = teamFeed(1L, "[]");

        assertThat(AnnouncementAudienceMatcher.isAudienceRestricted(feed)).isTrue();
        assertThat(judge(feed, 3L)).isFalse();
    }

    // ───────── AC-B4b 500 チーム ─────────

    @ParameterizedTest(name = "区切り「{0}」")
    @ValueSource(strings = {", ", ","})
    @DisplayName("AC-B4b 500 チームを選んだ告知で、500 番目（末尾）と 250 番目のチームに一致し、範囲外の 501 には一致しない")
    void fiveHundredTeams(String delimiter) {
        String stored = LongStream.rangeClosed(1, 500).mapToObj(Long::toString)
                .collect(Collectors.joining(delimiter, "[", "]"));
        AnnouncementFeedEntity feed = teamFeed(1L, stored);

        assertThat(judge(feed, 500L)).as("500 番目").isTrue();
        assertThat(judge(feed, 250L)).as("250 番目").isTrue();
        assertThat(judge(feed, 1L)).as("先頭").isTrue();
        assertThat(judge(feed, 501L)).as("範囲外").isFalse();
    }

    // ───────── AC-B10 matchingPairs（解析は告知1件につき1回） ─────────

    @Nested
    @ExtendWith(MockitoExtension.class)
    @DisplayName("AC-B10 matchingPairs の照合")
    class MatchingPairs {

        @Mock private TeamOrgMembershipQueryService membershipQueryService;
        @Mock private OrgTeamGroupService orgTeamGroupService;
        @Mock private AnnouncementFeedGroupSnapshotRepository snapshotRepository;
        @Mock private AnnouncementFeedQueryRepository feedQueryRepository;
        @Mock private AnnouncementFeedRepository feedRepository;

        @InjectMocks
        private AnnouncementAudienceMatcher matcher;

        private final List<Long> candidates = List.of(1L, 2L, 3L, 4L, 5L);

        @BeforeEach
        void activeTeams() {
            given(membershipQueryService.findActiveTeamGroupAssignmentsIn(eq(ORG_ID), anyCollection()))
                    .willReturn(candidates.stream().map(t -> new ActiveTeamGroupAssignment(t, null)).toList());
        }

        @Test
        @DisplayName("読み戻しの形 [1, 3] の告知は、候補 T1〜T5 のうち T1 と T3 に一致する（2 番目の T3 を取りこぼさない）")
        void normalizedArrayMatchesEverySelectedTeam() {
            AnnouncementFeedEntity feed = teamFeed(10L, "[1, 3]");

            Map<Long, Set<Long>> pairs = matcher.matchingPairs(List.of(feed), candidates);

            assertThat(pairs).containsOnlyKeys(10L);
            assertThat(pairs.get(10L)).containsExactlyInAnyOrder(1L, 3L);
        }

        @Test
        @DisplayName("不正な告知はどの候補にも一致せず、候補が5チームでも WARN は告知1件につき1回（チームごとに解析しない）")
        void malformedFeedIsParsedOncePerFeed() {
            AnnouncementFeedEntity broken = teamFeed(11L, "[1, [3]]");
            AnnouncementFeedEntity valid = teamFeed(12L, "[2, 5]");

            Map<Long, Set<Long>> pairs = matcher.matchingPairs(List.of(broken, valid), candidates);

            assertThat(pairs).as("不正な告知はキーに現れない").doesNotContainKey(11L);
            assertThat(pairs.get(12L)).containsExactlyInAnyOrder(2L, 5L);
            assertThat(warnings()).as("不正な告知1件につき WARN は1回").hasSize(1);
        }
    }

    // ───────── フィクスチャ ─────────

    private static boolean judge(AnnouncementFeedEntity feed, Long teamId) {
        return AnnouncementAudienceMatcher.judgeOne(feed, teamId, null, Set.of(), Set.of());
    }

    private List<ILoggingEvent> warnings() {
        return appender.list.stream().filter(e -> e.getLevel() == Level.WARN).toList();
    }

    private static AnnouncementFeedEntity teamFeed(long id, String targetTeamIds) {
        return AnnouncementFeedEntity.builder()
                .id(id)
                .scopeType(AnnouncementScopeType.ORGANIZATION)
                .scopeId(ORG_ID)
                .sourceType(AnnouncementSourceType.BULLETIN_THREAD)
                .sourceId(id)
                .titleCache("告知" + id)
                .targetTeamIds(targetTeamIds)
                .build();
    }
}
