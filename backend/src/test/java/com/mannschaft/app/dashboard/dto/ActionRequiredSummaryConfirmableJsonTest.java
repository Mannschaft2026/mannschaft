package com.mannschaft.app.dashboard.dto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261002-1602 不具合2: {@code ActionRequiredSummaryResponse.confirmable} の JSON 契約
 * （陣立て書 PR1: {@code confirmable{unconfirmed_count, items[id,title,priority,deadline_at,created_at]}}）。
 *
 * <p>FE（ScopeActionRequiredWidget・バッジ）が読む項目名を固定する。DTO の形はスタブで先に置いたため、
 * 本テストは試練段階でも緑（契約の固定）。</p>
 */
@DisplayName("ActionRequiredSummaryResponse.confirmable の JSON 契約（CMP-261002-1602）")
class ActionRequiredSummaryConfirmableJsonTest {

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();

    @Test
    @DisplayName("confirmable は unconfirmed_count と items[id,title,priority,deadline_at,created_at] を snake_case で出す")
    void confirmableJsonShape() throws Exception {
        ActionRequiredSummaryResponse response = ActionRequiredSummaryResponse.builder()
                .circulation(ActionRequiredSummaryResponse.CirculationSection.builder()
                        .unconfirmedCount(0).items(List.of()).build())
                .survey(ActionRequiredSummaryResponse.SurveySection.builder()
                        .unansweredCount(0).items(List.of()).build())
                .attendance(ActionRequiredSummaryResponse.AttendanceSection.builder()
                        .unansweredCount(0).items(List.of()).build())
                .confirmable(ActionRequiredSummaryResponse.ConfirmableSection.builder()
                        .unconfirmedCount(1)
                        .items(List.of(ActionRequiredSummaryResponse.ConfirmableItem.builder()
                                .id(77L).title("確認").priority("HIGH").build()))
                        .build())
                .totalActionCount(1)
                .build();

        JsonNode json = objectMapper.readTree(objectMapper.writeValueAsString(response));

        JsonNode confirmable = json.path("confirmable");
        assertThat(confirmable.path("unconfirmed_count").asLong()).isEqualTo(1);
        JsonNode item = confirmable.path("items").get(0);
        assertThat(item.path("id").asLong()).isEqualTo(77L);
        assertThat(item.path("title").asText()).isEqualTo("確認");
        assertThat(item.path("priority").asText()).isEqualTo("HIGH");
        assertThat(item.has("deadline_at")).isTrue();
        assertThat(item.has("created_at")).isTrue();
        assertThat(json.path("total_action_count").asLong()).isEqualTo(1);
    }
}
