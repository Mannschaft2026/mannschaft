package com.mannschaft.app.recruitment.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LiftPenaltyRequestTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @ParameterizedTest
    @ValueSource(strings = {"AUTO_EXPIRED", "ADMIN_MANUAL", "DISPUTE_REVOKED"})
    @DisplayName("旧解除理由の3つを受け付ける")
    void acceptsExistingReasons(String reason) throws Exception {
        var request = mapper.readValue(
                "{\"liftReason\":\"%s\",\"liftNote\":\"memo\"}".formatted(reason), LiftPenaltyRequest.class);

        assertThat(request.getLiftReason().name()).isEqualTo(reason);
        assertThat(request.getLiftNote()).isEqualTo("memo");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"NO_SHOW_WAIVER\"", "3"})
    @DisplayName("免除用の文字列値と範囲外の数値を拒否する")
    void rejectsValuesOutsideLegacyReasons(String jsonValue) {
        assertThatThrownBy(() -> mapper.readValue(
                "{\"liftReason\":%s}".formatted(jsonValue), LiftPenaltyRequest.class))
                .isInstanceOf(InvalidFormatException.class);
    }
}
