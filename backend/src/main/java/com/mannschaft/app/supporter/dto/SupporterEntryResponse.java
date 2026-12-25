package com.mannschaft.app.supporter.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * サポーター申請の入口 API の応答（CMP-261010-1128 §2.1-1）。名前と本人の状態だけを返し、スコープの中身は返さない。
 *
 * @param scopeType    TEAM または ORGANIZATION
 * @param name         チーム名・組織名
 * @param followStatus 本人の状態（NONE / PENDING / APPROVED。SUPPORTER 在籍があれば APPROVED を優先）
 */
public record SupporterEntryResponse(
        @Schema(description = "TEAM または ORGANIZATION", allowableValues = {"TEAM", "ORGANIZATION"},
                requiredMode = Schema.RequiredMode.REQUIRED)
        String scopeType,
        @Schema(description = "チーム名・組織名", requiredMode = Schema.RequiredMode.REQUIRED)
        String name,
        @Schema(description = "本人の状態（SUPPORTER 在籍があれば APPROVED を優先）",
                allowableValues = {"NONE", "PENDING", "APPROVED"}, requiredMode = Schema.RequiredMode.REQUIRED)
        String followStatus) {
}
