package com.mannschaft.app.recruitment.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.recruitment.RecruitmentErrorCode;
import com.mannschaft.app.recruitment.service.RecruitmentMutationScope;
import com.mannschaft.app.recruitment.RecruitmentParticipantType;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * F03.11 募集への参加申込リクエスト。
 * participantType=USER → user_id は SecurityUtils から取得 (ボディには含めない)
 * participantType=TEAM → teamId 必須
 */
@Getter
@RequiredArgsConstructor
public class ApplyToRecruitmentRequest {

    @NotNull
    private final RecruitmentParticipantType participantType;

    private final Long teamId;

    @Size(max = 500)
    private final String note;

    @JsonIgnore
    @Schema(hidden = true)
    private RecruitmentMutationScope mutationScope;

    /** 認可ファサードからだけ受け取る保存対象と削除世代。 */
    @JsonIgnore
    @Schema(hidden = true)
    public ApplyToRecruitmentRequest withMutationScope(RecruitmentMutationScope scope) {
        this.mutationScope = scope;
        return this;
    }

    @JsonIgnore
    @Schema(hidden = true)
    public RecruitmentMutationScope getMutationScope() {
        if (mutationScope == null) {
            throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
        }
        return mutationScope;
    }
}
