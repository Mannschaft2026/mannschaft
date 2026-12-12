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
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/** 既存公開処理と本人保護付き公開処理で同じ業務規則を使用する。 */
final class BlogRanchNativeMutationRules {
    private BlogRanchNativeMutationRules() { }

    /**
     * チーム・組織の記事（直接記事）の状態遷移表（F06.1「PATCH /publish」の全体の遷移表。CMP-261206-2032 で確定、
     * CMP-261207-0832 で実装）。前の状態 → 許す後の状態。表に無い遷移（同じ状態への遷移、{@code PENDING_REVIEW}・
     * {@code REJECTED}・{@code PENDING_SELF_REVIEW} への遷移を含む）は 409 CMS_008。旧ワークフローの残り
     * （{@code PENDING_REVIEW}・{@code REJECTED}）から出られるのは {@code DRAFT} だけ。役割の判定（403）は書込の門が
     * 先に行う。
     */
    private static final Map<PostStatus, Set<PostStatus>> SCOPE_POST_TRANSITIONS = buildScopePostTransitions();

    private static Map<PostStatus, Set<PostStatus>> buildScopePostTransitions() {
        Map<PostStatus, Set<PostStatus>> table = new EnumMap<>(PostStatus.class);
        for (PostStatus status : PostStatus.values()) {
            table.put(status, EnumSet.noneOf(PostStatus.class));
        }
        table.put(PostStatus.DRAFT, EnumSet.of(PostStatus.PUBLISHED));
        table.put(PostStatus.PUBLISHED, EnumSet.of(PostStatus.ARCHIVED, PostStatus.DRAFT, PostStatus.UNPUBLISHED));
        table.put(PostStatus.ARCHIVED, EnumSet.of(PostStatus.PUBLISHED));
        table.put(PostStatus.UNPUBLISHED, EnumSet.of(PostStatus.PUBLISHED, PostStatus.DRAFT));
        table.put(PostStatus.PENDING_REVIEW, EnumSet.of(PostStatus.DRAFT));
        table.put(PostStatus.REJECTED, EnumSet.of(PostStatus.DRAFT));
        // 旧データ救済（CMP-261207-0832 検分の裁定）: 直接記事のセルフレビューは 409 のため、下書きへ戻す道だけを残す
        table.put(PostStatus.PENDING_SELF_REVIEW, EnumSet.of(PostStatus.DRAFT));
        return Collections.unmodifiableMap(table);
    }

    /**
     * 公開ステータスを変える。
     *
     * <p>チーム・組織の記事は {@link #SCOPE_POST_TRANSITIONS} の遷移表で全体を検証し、表に無い遷移は
     * {@link CmsErrorCode#INVALID_STATUS_TRANSITION}（409 CMS_008）にする（CMP-261207-0832）。</p>
     *
     * <p>個人ブログの記事は従来どおり、非公開（{@link PostStatus#UNPUBLISHED}）が関わる遷移だけを検証する
     * （CMP-261202-1047）。入るのは PUBLISHED からだけ、出るのは PUBLISHED（再公開）と DRAFT（下書きへ戻す）だけで、
     * それ以外は 409 CMS_008。</p>
     *
     * <p>再公開（UNPUBLISHED → PUBLISHED）は即時で、{@code publishedAt} の指定（予約再公開）は
     * {@link CommonErrorCode#COMMON_001}（400）。直接記事では DRAFT 以外（ARCHIVED など）からの公開に
     * {@code publishedAt} を付けても同じく 400（予約できるのは下書きだけ）。拒否したとき記事は変えない。</p>
     *
     * <p>直接記事を旧ワークフローの状態（PENDING_REVIEW・REJECTED・PENDING_SELF_REVIEW）から DRAFT へ戻すときは、
     * 未来の {@code published_at} も含めて必ず NULL にする。</p>
     */
    static PostStatus changeStatus(BlogPostEntity entity, PublishRequest request, LocalDateTime baseTime) {
        PostStatus status = EnumInputParser.parse(PostStatus.class, request.getStatus(), "status");
        PostStatus current = entity.getStatus();
        if (isScopePost(entity)) {
            assertScopePostTransition(current, status);
            if (current != PostStatus.DRAFT && status == PostStatus.PUBLISHED && request.getPublishedAt() != null) {
                throw new BusinessException(CommonErrorCode.COMMON_001);
            }
            if (status == PostStatus.DRAFT && LEGACY_WORKFLOW_STATUSES.contains(current)) {
                entity.returnToDraftClearingSchedule();
                return status;
            }
        } else {
            assertUnpublishedTransition(current, status);
        }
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

    /** 旧ワークフローの残りの状態。直接記事ではここから DRAFT へ戻すとき予約も消す。 */
    private static final Set<PostStatus> LEGACY_WORKFLOW_STATUSES = Collections.unmodifiableSet(
            EnumSet.of(PostStatus.PENDING_REVIEW, PostStatus.REJECTED, PostStatus.PENDING_SELF_REVIEW));

    /** チーム・組織の記事（直接記事）か。 */
    private static boolean isScopePost(BlogPostEntity entity) {
        return entity.getTeamId() != null || entity.getOrganizationId() != null;
    }

    /** 直接記事の遷移表に無い遷移は 409 CMS_008。 */
    private static void assertScopePostTransition(PostStatus current, PostStatus next) {
        if (!SCOPE_POST_TRANSITIONS.get(current).contains(next)) {
            throw new BusinessException(CmsErrorCode.INVALID_STATUS_TRANSITION);
        }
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

    /**
     * セルフレビューの結果を反映する。個人ブログの記事だけが対象で、チーム・組織の記事（直接記事）は状態を問わず
     * 409 CMS_008（CMP-261207-0832。直接記事に残った PENDING_SELF_REVIEW は PATCH /publish で DRAFT へ戻す）。
     */
    static void selfReview(BlogPostEntity entity, SelfReviewRequest request, LocalDateTime baseTime) {
        if (isScopePost(entity) || entity.getStatus() != PostStatus.PENDING_SELF_REVIEW) {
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
