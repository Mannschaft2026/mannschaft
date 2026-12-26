package com.mannschaft.app.workflow.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.List;

/**
 * ワークフローテンプレート更新リクエストDTO。
 */
@Getter
@RequiredArgsConstructor
public class UpdateWorkflowTemplateRequest {

    @NotBlank
    @Size(max = 100)
    private final String name;

    @Size(max = 500)
    private final String description;

    @Size(max = 50)
    private final String icon;

    @Size(max = 7)
    private final String color;

    @NotNull
    private final Boolean isSealRequired;

    private final Integer sortOrder;

    @NotNull
    private final Long version;

    /** 承認ステップ。1〜3 件が必須。 */
    @NotNull
    @Size(min = 1, max = 3)
    private final List<@NotNull @Valid TemplateStepRequest> steps;

    /** 入力項目。未指定（null）なら既存の項目を残し、空配列なら全て消す。 */
    private final List<@NotNull @Valid TemplateFieldRequest> fields;
}
