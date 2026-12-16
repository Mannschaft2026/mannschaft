package com.mannschaft.app.cms.publication;

import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.service.BlogScheduledPublishBatchService;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261207-0834 予約掲載と予約公開バッチ（試練）。AC-28a・28c・42（バッチ側）。
 *
 * <p>予約公開バッチは自分でトランザクションを張るため、このクラスはテストのトランザクションを持たない。
 * 時刻はバッチの壁時計（{@code wallClock}）を固定時計に差し替えて決める（終わったら必ず戻す）。
 * API の {@code scheduledAt} はオフセット付きの瞬間で送り、写しの {@code published_at} はサーバーの壁時計の
 * ローカル時刻で入る（{@link UserZoneLocalDateTimeParser#SERVER_ZONE}）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0834 予約掲載と予約公開バッチ（試練）")
class BlogPublicationScheduleIT extends BlogPublicationItSupport {

    @Autowired
    private BlogScheduledPublishBatchService batchService;

    private void runBatchAt(LocalDateTime wallTime) {
        Object target = AopTestUtils.getTargetObject(batchService);
        Clock original = (Clock) ReflectionTestUtils.getField(target, "wallClock");
        try {
            ReflectionTestUtils.setField(target, "wallClock",
                    Clock.fixed(wallTime.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant(),
                            UserZoneLocalDateTimeParser.SERVER_ZONE));
            batchService.publishScheduledPosts();
        } finally {
            ReflectionTestUtils.setField(target, "wallClock", original);
        }
    }

    private Map<String, Object> approveScheduled(OffsetDateTime at) throws Exception {
        long postId = personalPost(c.yamada);
        UUID id = pendingRequest(postId, c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY);
        Map<String, Object> body = approveBody(1, "MEMBERS_ONLY");
        body.put("scheduledAt", at.toString());
        assertThat(outcome(approve(c.bucho, id, body))).isEqualTo("200");
        return liveTeamCopy(postId, c.soccer);
    }

    private static LocalDateTime wall(OffsetDateTime at) {
        return at.atZoneSameInstant(UserZoneLocalDateTimeParser.SERVER_ZONE).toLocalDateTime();
    }

    @Test
    @DisplayName("AC-28a: 未来の scheduledAt で承認すると写しは DRAFT＋published_at=scheduledAt で作られ、予約公開バッチで PUBLISHED になる")
    void ac28a_予約掲載() throws Exception {
        OffsetDateTime at = OffsetDateTime.now(ZoneOffset.UTC).plusDays(3).truncatedTo(ChronoUnit.SECONDS);
        Map<String, Object> copy = approveScheduled(at);
        assertThat(copy.get("status")).isEqualTo("DRAFT");
        assertThat(((Timestamp) copy.get("published_at")).toLocalDateTime()).isEqualTo(wall(at));

        runBatchAt(wall(at).plusMinutes(1));
        assertThat(postRow(((Number) copy.get("id")).longValue()).get("status")).isEqualTo("PUBLISHED");
    }

    @Test
    @DisplayName("AC-28c: 予約時刻の 1 秒前のバッチでは公開されず、ちょうど・1 秒後では公開される（固定時計）")
    void ac28c_時刻の境界() throws Exception {
        OffsetDateTime at = OffsetDateTime.now(ZoneOffset.UTC).plusDays(4).truncatedTo(ChronoUnit.SECONDS);
        long exact = ((Number) approveScheduled(at).get("id")).longValue();
        OffsetDateTime later = at.plusHours(1);
        long after = ((Number) approveScheduled(later).get("id")).longValue();

        runBatchAt(wall(at).minusSeconds(1));
        assertThat(postRow(exact).get("status")).as("1 秒前").isEqualTo("DRAFT");
        runBatchAt(wall(at));
        assertThat(postRow(exact).get("status")).as("ちょうど").isEqualTo("PUBLISHED");

        runBatchAt(wall(later).minusSeconds(1));
        assertThat(postRow(after).get("status")).as("1 秒前").isEqualTo("DRAFT");
        runBatchAt(wall(later).plusSeconds(1));
        assertThat(postRow(after).get("status")).as("1 秒後").isEqualTo("PUBLISHED");
    }

    @Test
    @DisplayName("AC-42: 予約中の写しを取り下げると、予約時刻を過ぎてもバッチで公開されない")
    void ac42_取り下げた予約は公開されない() throws Exception {
        OffsetDateTime at = OffsetDateTime.now(ZoneOffset.UTC).plusDays(5).truncatedTo(ChronoUnit.SECONDS);
        long copy = ((Number) approveScheduled(at).get("id")).longValue();
        assertThat(outcome(withdraw(c.bucho, copy))).isEqualTo("204");

        runBatchAt(wall(at).plusMinutes(1));
        Map<String, Object> row = postRow(copy);
        assertThat(row.get("deleted_at")).isNotNull();
        assertThat(row.get("status")).isEqualTo("DRAFT");
    }
}
