package com.mannschaft.app.template.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.List;

/**
 * テンプレート作成リクエスト。
 */
@Getter
@RequiredArgsConstructor
public class CreateTemplateRequest {

    @NotBlank
    @Size(max = 100)
    // @NotBlank は全角空白を空白とみなさないため、更新と同じ条件で補う
    @Pattern(regexp = "(?Us).*\\S.*", message = "名前を空にすることはできません")
    private final String name;

    @NotBlank
    @Size(max = 50)
    @Pattern(regexp = "^[a-z0-9-]+$", message = "slugは半角英小文字・数字・ハイフンのみ使用できます")
    private final String slug;

    @Size(max = 500)
    private final String description;

    @Size(max = 50)
    private final String category;

    private final List<@NotNull Long> moduleIds;
}
