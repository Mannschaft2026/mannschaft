package com.mannschaft.app.onboarding.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * ユーザーサマリー（内部DTO）。進捗一覧等で使用。
 *
 * <p>他ドメインにも同名の {@code UserSummary} があり、OpenAPI はクラス名だけで型を束ねるため、
 * 型名を分けないと生成型が別ドメインの形（{@code avatarUrl} なし）になる。</p>
 */
@Schema(name = "OnboardingUserSummary")
public record UserSummary(
        Long id,
        String displayName,
        String avatarUrl
) {}
