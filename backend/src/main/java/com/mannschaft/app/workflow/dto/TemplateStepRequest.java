package com.mannschaft.app.workflow.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * テンプレートステップ定義リクエストDTO。
 */
@Getter
@RequiredArgsConstructor
public class TemplateStepRequest {

    @NotNull
    private final Integer stepOrder;

    @NotBlank
    @Size(max = 100)
    private final String name;

    @NotBlank
    @Size(max = 10)
    private final String approvalType;

    /** 承認者の指定方式。{@code USER}（個人で指定）だけを受け付ける。 */
    @NotBlank
    @Size(max = 10)
    private final String approverType;

    /** 承認者の利用者 ID。数値の JSON 配列の文字列（例: {@code [5,12]}）。1 人以上が必須。 */
    private final String approverUserIds;

    @Size(max = 30)
    private final String approverRole;

    private final Short autoApproveDays;
}
