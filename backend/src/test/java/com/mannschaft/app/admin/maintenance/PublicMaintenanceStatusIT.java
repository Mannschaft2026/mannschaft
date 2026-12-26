package com.mannschaft.app.admin.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.admin.MaintenanceMode;
import com.mannschaft.app.admin.MaintenanceStatus;
import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.admin.entity.MaintenanceScheduleEntity;
import com.mannschaft.app.admin.service.PublicMaintenanceStatusService;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** CMP-261224-2207 試練: 公開のメンテナンス状態 API（AC-27）。 */
@DisplayName("稼働モード: 公開のメンテナンス状態（AC-27）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class PublicMaintenanceStatusIT extends AbstractMaintenanceModeIT {

    @Autowired private PublicMaintenanceStatusService statusService;

    @Test
    @DisplayName("AC-27: 予定0件・通常稼働なら未ログインで 200・NORMAL・予告なし")
    void AC27_予定が無ければ予告なし() throws Exception {
        MvcResult result = get(STATUS_API, null);

        assertThat(statusOf(result)).isEqualTo(200);
        JsonNode data = json(result).path("data");
        assertThat(data.path("mode").asText()).isEqualTo("NORMAL");
        assertThat(data.path("endsAt").isNull() || data.path("endsAt").isMissingNode()).as("終了予定なし").isTrue();
        assertThat(data.path("upcoming").isArray()).as("予告は空の配列（null でない）").isTrue();
        assertThat(data.path("upcoming")).isEmpty();
    }

    @Test
    @DisplayName("AC-27: 予告は開始24時間前ちょうどから載り、1秒前には載らない")
    void AC27_予告は24時間前ちょうどから() throws Exception {
        LocalDateTime startsAt = LocalDateTime.of(2034, 5, 10, 2, 0);
        mode.schedule(MaintenanceMode.READ_ONLY, MaintenanceStatus.SCHEDULED, startsAt, startsAt.plusHours(1), "境界の予定");

        assertThat(upcomingTitlesAt(startsAt.minusHours(24).minusSeconds(1))).as("24時間と1秒前").isEmpty();
        assertThat(upcomingTitlesAt(startsAt.minusHours(24))).as("24時間前ちょうど").containsExactly("境界の予定");
        assertThat(upcomingTitlesAt(startsAt.minusSeconds(1))).as("開始1秒前").containsExactly("境界の予定");
    }

    @Test
    @DisplayName("AC-27: 予告はタイトル・本文・開始・終了・モードだけで、内部 ID と作成者を含まない。取り消した予定は載らない")
    void AC27_内部IDと作成者を含まない() throws Exception {
        MaintenanceScheduleEntity planned = mode.schedule(MaintenanceMode.READ_ONLY, MaintenanceStatus.SCHEDULED,
                Duration.ofHours(2), Duration.ofHours(3));
        mode.schedule(MaintenanceMode.READ_ONLY, MaintenanceStatus.CANCELLED, Duration.ofHours(4), Duration.ofHours(5));
        mode.schedule(MaintenanceMode.READ_ONLY, MaintenanceStatus.COMPLETED, Duration.ofHours(6), Duration.ofHours(7));

        MvcResult result = get(STATUS_API, null);

        assertThat(statusOf(result)).isEqualTo(200);
        JsonNode data = json(result).path("data");
        assertThat(fields(data)).containsExactlyInAnyOrder("mode", "endsAt", "upcoming");
        assertThat(data.path("upcoming")).hasSize(1);
        JsonNode notice = data.path("upcoming").get(0);
        assertThat(fields(notice)).containsExactlyInAnyOrder("title", "message", "startsAt", "endsAt", "mode");
        assertThat(notice.path("title").asText()).isEqualTo(planned.getTitle());
        assertThat(notice.path("message").asText()).isEqualTo(planned.getMessage());
        assertThat(notice.path("mode").asText()).isEqualTo("READ_ONLY");
        assertThat(notice.path("startsAt").asText()).isNotBlank();
        assertThat(notice.path("endsAt").asText()).isNotBlank();
    }

    @Test
    @DisplayName("AC-27: 全面停止中も公開 API は 200 で、モードと終了予定を返す")
    void AC27_全面停止中も読める() throws Exception {
        MaintenanceScheduleEntity active = mode.schedule(MaintenanceMode.MAINTENANCE, MaintenanceStatus.ACTIVE,
                Duration.ofMinutes(-5), Duration.ofMinutes(30));
        mode.enter(SystemOperationMode.MAINTENANCE, active.getId());

        MvcResult result = get(STATUS_API, null);

        assertThat(statusOf(result)).isEqualTo(200);
        JsonNode data = json(result).path("data");
        assertThat(data.path("mode").asText()).isEqualTo("MAINTENANCE");
        assertThat(data.path("endsAt").asText(null)).as("終了予定").isNotBlank();
        assertThat(data.path("upcoming")).as("実施中の予定は予告に載せない").isEmpty();
    }

    @Test
    @DisplayName("AC-27: 即時切替のメッセージは公開 API に出ない（運営 API では読める）")
    void AC27_切替のメッセージは公開しない() throws Exception {
        String message = "内部向けの覚え書き-" + UUID.randomUUID();
        assertThat(statusOf(send(HttpMethod.PUT, MODE_API, operatorToken,
                "{\"mode\":\"READ_ONLY\",\"message\":\"" + message + "\"}"))).isEqualTo(200);

        MvcResult result = get(STATUS_API, null);

        assertThat(statusOf(result)).isEqualTo(200);
        assertThat(json(result).path("data").path("mode").asText()).isEqualTo("READ_ONLY");
        assertThat(fields(json(result).path("data"))).containsExactlyInAnyOrder("mode", "endsAt", "upcoming");
        assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).doesNotContain(message);
        assertThat(json(get(MODE_API, operatorToken)).path("data").path("message").asText()).isEqualTo(message);
    }

    /** 壁時計を固定して HTTP で読む（境界を1秒単位で見るため）。読み終えたら元の時計へ戻す。 */
    private List<String> upcomingTitlesAt(LocalDateTime jst) throws Exception {
        Object target = AopTestUtils.getUltimateTargetObject(statusService);
        Object original = ReflectionTestUtils.getField(target, "wallClock");
        ReflectionTestUtils.setField(target, "wallClock", Clock.fixed(
                jst.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant(), UserZoneLocalDateTimeParser.SERVER_ZONE));
        try {
            MvcResult result = get(STATUS_API, null);
            assertThat(statusOf(result)).isEqualTo(200);
            List<String> titles = new ArrayList<>();
            json(result).path("data").path("upcoming").forEach(notice -> titles.add(notice.path("title").asText()));
            return titles;
        } finally {
            ReflectionTestUtils.setField(target, "wallClock", original);
        }
    }

    private static List<String> fields(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
