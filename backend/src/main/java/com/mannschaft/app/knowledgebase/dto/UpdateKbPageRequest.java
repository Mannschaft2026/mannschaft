package com.mannschaft.app.knowledgebase.dto;

import com.mannschaft.app.knowledgebase.PageAccessLevel;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * ナレッジベースページ更新リクエスト。body と icon は、省略・null なら変更なし、空文字なら空にする。
 */
public record UpdateKbPageRequest(
        @NotBlank @Size(max = 200) String title,
        String body,
        @Size(max = 50) String icon,
        PageAccessLevel accessLevel,
        @NotNull Long version
) {}
