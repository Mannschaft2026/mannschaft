package com.mannschaft.app.moderation.dto;

import com.mannschaft.app.moderation.AppealStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.Instant;

/**
 * 異議申立ての管理者一覧（SYSTEM_ADMIN 用）の1行。
 *
 * <p>申請者本人が読むトークン認証側の {@link AppealResponse} とは分ける。表示名など管理者だけに要る項目を
 * 本人向けの応答へ混ぜないため。</p>
 */
@Getter
@RequiredArgsConstructor
public class AdminAppealResponse {

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private final Long id;

    @Schema(description = "申請者のユーザーID", requiredMode = Schema.RequiredMode.REQUIRED)
    private final Long userId;

    @Schema(description = "申請者の表示名。退会・削除済みで解決できないときは null",
            requiredMode = Schema.RequiredMode.REQUIRED, types = {"string", "null"})
    private final String displayName;

    @Schema(description = "対象の通報ID", requiredMode = Schema.RequiredMode.REQUIRED)
    private final Long reportId;

    @Schema(description = "対象の対応（措置）ID", requiredMode = Schema.RequiredMode.REQUIRED)
    private final Long actionId;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private final AppealStatus status;

    @Schema(description = "申立て理由。未送信（INVITED）のときは null",
            requiredMode = Schema.RequiredMode.REQUIRED, types = {"string", "null"})
    private final String appealReason;

    @Schema(description = "判定者のユーザーID。未判定のときは null",
            requiredMode = Schema.RequiredMode.REQUIRED, types = {"integer", "null"}, format = "int64")
    private final Long reviewedBy;

    @Schema(description = "判定メモ。無いときは null",
            requiredMode = Schema.RequiredMode.REQUIRED, types = {"string", "null"})
    private final String reviewNote;

    @Schema(description = "判定日時。未判定のときは null",
            requiredMode = Schema.RequiredMode.REQUIRED, types = {"string", "null"}, format = "date-time")
    private final Instant reviewedAt;

    @Schema(description = "作成日時", requiredMode = Schema.RequiredMode.REQUIRED)
    private final Instant createdAt;
}
