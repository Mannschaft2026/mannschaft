package com.mannschaft.app.shiftbudget.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * CMP-260910-1558: 確定済み消化の解除リクエスト。
 *
 * <p>解除は会計判断を伴う管理操作のため、理由を必須とし監査ログへ残す。</p>
 */
public record ConfirmedConsumptionReleaseRequest(

        @JsonProperty("reason")
        @NotBlank(message = "解除の理由を入力してください")
        @Size(max = 500, message = "解除の理由は500文字以内で入力してください")
        String reason
) {
}
