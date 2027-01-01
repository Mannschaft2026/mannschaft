package com.mannschaft.app.recruitment.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.recruitment.RecruitmentErrorCode;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.service.RecruitmentMutationScope;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecruitmentMutationScopeJsonTest {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void 書込の認可情報はJSONから設定も取得もできない(boolean update) throws Exception {
        String json = """
                {"mutationScope":{"type":"TEAM","id":123,"generation":0}}
                """;
        var scope = new RecruitmentMutationScope(RecruitmentScopeType.TEAM, 456L, 1L);
        Object request;
        if (update) {
            var parsed = mapper.readValue(json, UpdateRecruitmentListingRequest.class);
            assertThatThrownBy(parsed::getMutationScope).isInstanceOfSatisfying(BusinessException.class,
                    error -> assertThat(error.getErrorCode()).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));
            request = parsed.withMutationScope(scope);
            assertThat(parsed.getMutationScope()).isSameAs(scope);
        } else {
            var parsed = mapper.readValue(json, ApplyToRecruitmentRequest.class);
            assertThatThrownBy(parsed::getMutationScope).isInstanceOfSatisfying(BusinessException.class,
                    error -> assertThat(error.getErrorCode()).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));
            request = parsed.withMutationScope(scope);
            assertThat(parsed.getMutationScope()).isSameAs(scope);
        }
        assertThat(mapper.valueToTree(request).has("mutationScope")).isFalse();
    }
}
