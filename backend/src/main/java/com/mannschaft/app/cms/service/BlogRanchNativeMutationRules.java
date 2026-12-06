package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.dto.PublishRequest;
import com.mannschaft.app.cms.dto.SelfReviewRequest;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.EnumInputParser;
import java.time.LocalDateTime;

/** 既存公開処理と本人保護付き公開処理で同じ業務規則を使用する。 */
final class BlogRanchNativeMutationRules {
    private BlogRanchNativeMutationRules() { }

    /**
     * 公開ステータスを変える。
     *
     * <p>非公開（{@link PostStatus#UNPUBLISHED}）が関わる遷移だけを検証する（CMP-261202-1047。他の遷移は従来どおり
     * 検証しない）。入るのは PUBLISHED からだけ、出るのは PUBLISHED（再公開）と DRAFT（下書きへ戻す）だけで、
     * それ以外は {@link CmsErrorCode#INVALID_STATUS_TRANSITION}（409 CMS_008）。再公開は即時で、
     * {@code publishedAt} の指定（予約再公開）は {@link CommonErrorCode#COMMON_001}（400）。拒否したとき
     * 記事は変えない。</p>
     */
    static PostStatus changeStatus(BlogPostEntity entity, PublishRequest request, LocalDateTime baseTime) {
        PostStatus status = EnumInputParser.parse(PostStatus.class, request.getStatus(), "status");
        PostStatus current = entity.getStatus();
        assertUnpublishedTransition(current, status);
        if (current == PostStatus.UNPUBLISHED && status == PostStatus.PUBLISHED) {
            if (request.getPublishedAt() != null) {
                throw new BusinessException(CommonErrorCode.COMMON_001);
            }
            entity.republish(baseTime);
            return status;
        }
        if (status == PostStatus.REJECTED
                && (request.getRejectionReason() == null || request.getRejectionReason().isBlank())) {
            throw new BusinessException(CmsErrorCode.REJECTION_REASON_REQUIRED);
        }
        switch (status) {
            case PUBLISHED -> entity.publish(request.getPublishedAt(), baseTime);
            case REJECTED -> entity.reject(request.getRejectionReason());
            case UNPUBLISHED -> entity.markUnpublished();
            default -> entity.changeStatus(status, baseTime);
        }
        return status;
    }

    /** 非公開へ入るのは PUBLISHED からだけ、非公開から出るのは PUBLISHED・DRAFT へだけ。 */
    private static void assertUnpublishedTransition(PostStatus current, PostStatus next) {
        if (next == PostStatus.UNPUBLISHED && current != PostStatus.PUBLISHED) {
            throw new BusinessException(CmsErrorCode.INVALID_STATUS_TRANSITION);
        }
        if (current == PostStatus.UNPUBLISHED && next != PostStatus.PUBLISHED && next != PostStatus.DRAFT) {
            throw new BusinessException(CmsErrorCode.INVALID_STATUS_TRANSITION);
        }
    }

    static void selfReview(BlogPostEntity entity, SelfReviewRequest request, LocalDateTime baseTime) {
        if (entity.getStatus() != PostStatus.PENDING_SELF_REVIEW) {
            throw new BusinessException(CmsErrorCode.INVALID_STATUS_TRANSITION);
        }
        switch (request.getAction().toUpperCase()) {
            case "PUBLISH" -> entity.publish(entity.getPublishedAt(), baseTime);
            case "DRAFT" -> entity.changeStatus(PostStatus.DRAFT, baseTime);
            case "DELETE" -> entity.softDelete();
            default -> throw new BusinessException(CmsErrorCode.INVALID_STATUS_TRANSITION);
        }
    }
}
