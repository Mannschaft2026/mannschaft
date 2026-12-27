package com.mannschaft.app.template.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.List;

/**
 * テンプレート更新リクエスト。null の項目は変更しない。
 */
@Getter
@RequiredArgsConstructor
public class UpdateTemplateRequest {

    /** null は変更なし。指定する場合は空文字・空白のみを許さない。 */
    @Size(max = 100)
    @Pattern(regexp = "(?Us).*\\S.*", message = "名前を空にすることはできません")
    private final String name;

    @Size(max = 500)
    private final String description;

    @Size(max = 500)
    private final String iconUrl;

    @Size(max = 50)
    private final String category;

    private final Boolean isActive;

    private final List<@NotNull Long> moduleIds;
}
