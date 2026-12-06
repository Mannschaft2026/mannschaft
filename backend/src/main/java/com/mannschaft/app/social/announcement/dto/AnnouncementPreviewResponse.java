package com.mannschaft.app.social.announcement.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.mannschaft.app.bulletin.dto.AttachmentResponse;
import com.mannschaft.app.bulletin.dto.ThreadResponse;
import com.mannschaft.app.cms.dto.BlogPostResponse;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.social.announcement.AnnouncementScopeType;
import com.mannschaft.app.social.announcement.AnnouncementSourceType;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * F02.6 本文プレビュー。LOCKED の参照・本文は省略せず明示 null にする。
 *
 * <p>{@code blogPost.scope.teamSlug} / {@code organizationSlug} は付与していない（常に null）。
 * slug の付与は cms の {@code BlogPostScopeSlugResolver} が他ドメイン（team / organization）を呼んで行うが、
 * announcement ドメインからそれを呼ぶとドメインの取引の内側から他ドメインへ越境しうる（D-3T）ため呼ばない。
 * FE はプレビューの {@code blogPost.scope} の slug を遷移先に使わないこと。</p>
 *
 * <p>{@code paywall}（CMP-261205-0005）は LOCKED のときだけ付くロック表示（{@link GateCheckResponse} と同じ形。
 * accessible=false・titleHidden=false）。お知らせ自体の ANNOUNCEMENT ゲートと元ブログの POST ゲートのうちロックしている
 * ものの未充足項目の和集合（paymentItemId で重複除去）に、閲覧者本人が購入できるかの {@code payable} を付けたもの。
 * どちらのゲートが原因かは区別せず、元コンテンツの ID・URL は引き続き返さない。FULL のときは null。</p>
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AnnouncementPreviewResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Long feedId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) AnnouncementScopeType scopeType,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Long scopeId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = {"FULL", "LOCKED"}) String accessState,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) AnnouncementSourceType sourceType,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) Long sourceId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) String sourceUrl,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) BlogPostResponse blogPost,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) ThreadResponse bulletinThread,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<AttachmentResponse> attachments,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) GateCheckResponse paywall) {

    public AnnouncementPreviewResponse {
        attachments = List.copyOf(attachments);
    }

    /** LOCKED の応答。参照・本文・添付は返さず、ロック表示 {@code paywall} だけを返す。 */
    public static AnnouncementPreviewResponse locked(Long feedId, AnnouncementScopeType scopeType, Long scopeId,
                                                     GateCheckResponse paywall) {
        return new AnnouncementPreviewResponse(feedId, scopeType, scopeId, "LOCKED",
                null, null, null, null, null, List.of(), paywall);
    }

    /** FULL の応答（{@code paywall} は null）。 */
    public static AnnouncementPreviewResponse full(Long feedId, AnnouncementScopeType scopeType, Long scopeId,
                                                   AnnouncementSourceType sourceType, Long sourceId, String sourceUrl,
                                                   BlogPostResponse blogPost, ThreadResponse bulletinThread,
                                                   List<AttachmentResponse> attachments) {
        return new AnnouncementPreviewResponse(feedId, scopeType, scopeId, "FULL", sourceType, sourceId, sourceUrl,
                blogPost, bulletinThread, attachments, null);
    }
}
