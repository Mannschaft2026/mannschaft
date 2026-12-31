package com.mannschaft.app.cms.visibility;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.common.visibility.AbstractContentVisibilityResolver;
import com.mannschaft.app.common.visibility.ContentStatus;
import com.mannschaft.app.common.visibility.FollowBatchService;
import com.mannschaft.app.common.visibility.MembershipBatchQueryService;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.common.visibility.StandardVisibility;
import com.mannschaft.app.common.visibility.UserScopeRoleSnapshot;
import com.mannschaft.app.common.visibility.VisibilityMetrics;
import com.mannschaft.app.common.visibility.mapping.CmsVisibilityMapper;
import com.mannschaft.app.payment.constant.ContentGateType;
import com.mannschaft.app.payment.service.PaymentGateService;
import com.mannschaft.app.visibility.service.VisibilityTemplateEvaluator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.payment.spi.ClosedPaywallAudience;
import com.mannschaft.app.payment.spi.ContentGateTarget;

/**
 * BlogPost 用 {@link com.mannschaft.app.common.visibility.ContentVisibilityResolver}。
 *
 * <p>F00 共通可視性基盤 Phase B 第 1 弾。設計書
 * {@code docs/features/F00_content_visibility_resolver.md} §4.6 / §12.3 に従い、
 * {@link AbstractContentVisibilityResolver} の最小契約 (loadProjections / toStandard /
 * toContentStatus) のみを実装する。SystemAdmin 高速パス・status × visibility 合成・
 * 親 ORG 連鎖・監査ログ連携・メトリクスは基底クラスで一括対応される。
 *
 * <p><strong>F08.9 P4b — ペイウォール連結</strong>: {@link Visibility#CUSTOM} が付与されたブログ記事は
 * {@link StandardVisibility#CUSTOM} に写像され、本クラスの {@link #evaluateCustom} が呼ばれる。
 * {@link PaymentGateService#checkAccess} で受益者キー（閲覧者本人）の支払い状態を評価し、
 * アクセス可否を決定する（設計書 F08.9 02 §6 / F00 §5.1.4）。</p>
 */
@Component
public class BlogPostVisibilityResolver
        extends AbstractContentVisibilityResolver<Visibility, BlogPostVisibilityProjection> {

    // F08.9 P4b: content_payment_gates.content_type の値は ContentGateType.POST = "POST"
    private static final String CONTENT_TYPE_BLOG_POST = ContentGateType.POST;

    private final BlogPostRepository blogPostRepository;
    private final PaymentGateService paymentGateService;
    /** 範囲外（決済を含む）の閉鎖判定。閉鎖中の CUSTOM は所属者だけに無料で見せる（陣 A3-2）。 */
    private final ExtendedScopeGate extendedScopeGate;

    /** preview だけが事前に評価した strict 課金結果。通常の F00 context と混同しない。 */
    private record PreviewGateContext(Long contentId, GateCheckResponse gate) {
        private PreviewGateContext {
            java.util.Objects.requireNonNull(contentId);
            java.util.Objects.requireNonNull(gate);
        }
    }

    /** 一覧用: preview と同じ strict 課金結果を複数記事ぶんまとめて渡す（記事ごとに課金 SQL を再発行しない）。 */
    private record PreviewGatesContext(Map<Long, GateCheckResponse> gates) {
        private PreviewGatesContext {
            java.util.Objects.requireNonNull(gates);
        }
    }

    /**
     * 組織告知の一覧が、プレビュー（{@link #assertCanViewForPreview}）と同じ可否を一括で判定するための入口。
     * 呼び出し側が先に取った strict 課金結果を全記事に渡し、課金 HIDDEN（タイトルも隠す）の除外は呼び出し側で済ませている前提。
     * 通常の {@code filterAccessible} は変えない。
     */
    public java.util.Set<Long> filterAccessibleForPreview(java.util.Collection<Long> contentIds, Long viewerUserId,
                                                          Map<Long, GateCheckResponse> strictGates) {
        return filterAccessibleWithAdditionalAxisLoader(contentIds, viewerUserId,
                (rows, viewer) -> new PreviewGatesContext(strictGates));
    }

    /**
     * {@link #filterAccessibleForPreview} の委任版（CMP-261231-1620）。{@link #assertCanViewForPreviewDelegated} と同じ判定を、
     * 記事の所有スコープでの役割を委任役割（"MEMBER" / "SUPPORTER"）に差し替えて一括で行う。strict 課金結果は呼び出し側が
     * 先に取って渡し、課金 HIDDEN の除外も呼び出し側で済ませている前提。
     * 呼び出しは {@code BlogPostPreviewService}（組織告知の本文プレビューの正規経路）に限る（ArchUnit F02）。
     */
    public java.util.Set<Long> filterAccessibleForPreviewDelegated(java.util.Collection<Long> contentIds,
                                                                   Long viewerUserId,
                                                                   Map<Long, GateCheckResponse> strictGates,
                                                                   String delegatedRole) {
        return filterAccessibleDelegatedWithAdditionalAxisLoader(contentIds, viewerUserId, delegatedRole,
                (rows, viewer) -> new PreviewGatesContext(strictGates));
    }

    /** 通常 F00 と同じ判定本体に strict 結果を渡し、課金を lenient に再評価しない。 */
    public void assertCanViewForPreview(Long contentId, Long viewerUserId, GateCheckResponse strictGate) {
        PreviewGateContext context = new PreviewGateContext(contentId, strictGate);
        var decision = decideWithAdditionalAxisLoader(contentId, viewerUserId, (rows, viewer) -> context);
        if (!decision.allowed()) {
            throw new com.mannschaft.app.common.BusinessException(
                    decision.denyReason() == com.mannschaft.app.common.visibility.DenyReason.NOT_FOUND
                            ? com.mannschaft.app.common.visibility.VisibilityErrorCode.VISIBILITY_004
                            : com.mannschaft.app.common.visibility.VisibilityErrorCode.VISIBILITY_001);
        }
    }

    /**
     * 組織告知の宛先チームのメンバーへの本文プレビュー委任（ALIC-1 §2.3）。{@link #assertCanViewForPreview} と同じ本体を、
     * 記事の所有スコープでの役割を委任役割（"MEMBER" / "SUPPORTER"）に差し替えて評価する。strict 課金結果は呼び出し側が事前に評価して渡す。
     * 呼び出しは {@code BlogPostPreviewService}（組織告知の本文プレビューの正規経路）に限る。
     */
    public void assertCanViewForPreviewDelegated(Long contentId, Long viewerUserId, GateCheckResponse strictGate,
                                                 String delegatedRole) {
        PreviewGateContext context = new PreviewGateContext(contentId, strictGate);
        var decision = decideDelegatedWithAdditionalAxisLoader(contentId, viewerUserId, delegatedRole,
                (rows, viewer) -> context);
        if (!decision.allowed()) {
            throw new com.mannschaft.app.common.BusinessException(
                    decision.denyReason() == com.mannschaft.app.common.visibility.DenyReason.NOT_FOUND
                            ? com.mannschaft.app.common.visibility.VisibilityErrorCode.VISIBILITY_004
                            : com.mannschaft.app.common.visibility.VisibilityErrorCode.VISIBILITY_001);
        }
    }

    @Override
    protected boolean evaluateCustom(BlogPostVisibilityProjection row, Long viewerUserId,
                                     UserScopeRoleSnapshot snapshot, Object additionalAxisContext) {
        // 決済無効（範囲外の閉鎖中）は課金ゲートが無料扱い（誰でも閲覧可）を返すため、CUSTOM の可否をゲートだけで決めると
        // 他テナント・非所属にも本文が見える。閉鎖中の無料扱いは所属者だけ（陣 A3-2・マスター裁可 2026-12-06）。
        if (extendedScopeGate.isClosed()) {
            return viewerUserId != null && row != null
                    && ClosedPaywallAudience.canViewFree(
                    snapshot, viewerUserId, row.authorUserId(), row.scopeType(), row.scopeId());
        }
        if (additionalAxisContext instanceof PreviewGatesContext context) {
            GateCheckResponse gate = row == null ? null : context.gates().get(row.id());
            // 結果にない記事は評価不能として fail-closed。CUSTOM の購入条件は本文可否（preview と同じ基準）
            return viewerUserId != null && gate != null && (gate.isAccessible() || !gate.isTitleHidden());
        }
        if (additionalAxisContext instanceof PreviewGateContext context) {
            if (!context.contentId().equals(row.id())) {
                throw new IllegalStateException("preview 課金結果の参照が一致しません");
            }
            // CUSTOM の購入条件は本文可否。タイトル可視の未払い記事は preview 外側で LOCKED にする。
            return viewerUserId != null && (context.gate().isAccessible() || !context.gate().isTitleHidden());
        }
        return super.evaluateCustom(row, viewerUserId, snapshot, additionalAxisContext);
    }

    public BlogPostVisibilityResolver(
            BlogPostRepository blogPostRepository,
            PaymentGateService paymentGateService,
            ExtendedScopeGate extendedScopeGate,
            MembershipBatchQueryService membershipBatchQueryService,
            VisibilityTemplateEvaluator templateEvaluator,
            VisibilityMetrics visibilityMetrics,
            FollowBatchService followBatchService,
            @Autowired(required = false) AuditLogService auditLogService) {
        super(membershipBatchQueryService, templateEvaluator, visibilityMetrics,
                followBatchService, auditLogService);
        this.blogPostRepository = blogPostRepository;
        this.paymentGateService = paymentGateService;
        this.extendedScopeGate = extendedScopeGate;
    }

    @Override
    public ReferenceType referenceType() {
        return ReferenceType.BLOG_POST;
    }

    @Override
    protected List<BlogPostVisibilityProjection> loadProjections(Collection<Long> ids) {
        return blogPostRepository.findVisibilityProjectionsByIdIn(ids);
    }

    /**
     * 匿名名義（social_profile_id あり）の記事の FOLLOWERS_ONLY は PRIVATE に倒す（CMP-261008-1704 §2.1-3。作者のみ可視）。
     */
    @Override
    protected StandardVisibility adjustLevel(BlogPostVisibilityProjection row, StandardVisibility level) {
        if (level == StandardVisibility.FOLLOWERS_ONLY && row != null && row.socialProfileId() != null) {
            return StandardVisibility.PRIVATE;
        }
        return level;
    }

    @Override
    protected StandardVisibility toStandard(Visibility v) {
        return CmsVisibilityMapper.toStandard(v);
    }

    @Override
    protected ContentStatus toContentStatus(BlogPostVisibilityProjection row) {
        return mapStatus(row.status());
    }

    /**
     * F08.9 P4b — ペイウォール解錠判定（{@link StandardVisibility#CUSTOM} 経路）。
     *
     * <p>{@link Visibility#CUSTOM} が付与されたブログ記事のみここに到達する。
     * {@link PaymentGateService#checkAccess} で閲覧者本人（受益者キー）の支払い状態を評価する。</p>
     *
     * <p><strong>fail-closed 設計</strong>: {@code viewerUserId} が {@code null}（未認証）、
     * または {@code row} / {@code row.id()} が {@code null} の場合は閲覧拒否側に倒す。</p>
     *
     * @param row          判定対象の Projection
     * @param viewerUserId 閲覧者 user_id（{@code null} 可、未認証 = fail-closed）
     * @param snapshot     メンバーシップスナップショット（本メソッドでは不使用）
     * @return ペイウォール解錠済みなら {@code true}（ゲートなし＝誰でも閲覧可を含む）
     */
    @Override
    protected boolean evaluateCustom(
            BlogPostVisibilityProjection row,
            Long viewerUserId,
            UserScopeRoleSnapshot snapshot) {
        if (viewerUserId == null || row == null || row.id() == null) {
            // 未認証またはデータ不整合 → fail-closed（漏洩より過剰遮断・03_security §4）
            return false;
        }
        // 決済無効（範囲外の閉鎖中）は課金ゲートが無料扱い（誰でも閲覧可）を返すため、CUSTOM の可否をゲートだけで決めると
        // 他テナント・非所属にも本文が見える。閉鎖中の無料扱いは所属者だけ（陣 A3-2・マスター裁可 2026-12-06）。
        if (extendedScopeGate.isClosed()) {
            return ClosedPaywallAudience.canViewFree(
                    snapshot, viewerUserId, row.authorUserId(), row.scopeType(), row.scopeId());
        }
        return paymentGateService.checkAccess(CONTENT_TYPE_BLOG_POST, row.id(), viewerUserId,
                targetOf(row))
                .isAccessible();
    }

    /** F08.9 Phase 1: visibilityとは独立した課金軸をAND合成する。 */
    @Override
    protected boolean visibleByAdditionalAxis(
            BlogPostVisibilityProjection row, Long viewerUserId, UserScopeRoleSnapshot snapshot,
            StandardVisibility level, Object additionalAxisContext) {
        if (additionalAxisContext instanceof PreviewGatesContext context) {
            additionalAxisContext = context.gates();
        }
        if (additionalAxisContext instanceof PreviewGateContext context) {
            if (row == null || !context.contentId().equals(row.id())) {
                throw new IllegalStateException("preview 課金結果の参照が一致しません");
            }
            additionalAxisContext = Map.of(context.contentId(), context.gate());
        }
        if (level == StandardVisibility.CUSTOM) {
            return true; // 既存CUSTOM経路の判定を重複させない
        }
        if (isScopeAdmin(row, snapshot)) {
            return true;
        }
        if (!(additionalAxisContext instanceof Map<?, ?> gates) || row == null || row.id() == null) {
            // バッチ評価コンテキストを構築できない場合も、対象スコープ付きの単票判定で fail-closed を保つ。
            GateCheckResponse fallback = paymentGateService.checkAccess(
                    CONTENT_TYPE_BLOG_POST, row.id(), viewerUserId, targetOf(row));
            return fallback != null && fallback.isAccessible();
        }
        // バッチ結果に ID が無い場合は評価不能として fail-closed にする。
        if (!gates.containsKey(row.id())) {
            return false;
        }
        Object value = gates.get(row.id());
        return value instanceof GateCheckResponse response
                && (response.isAccessible() || !response.isTitleHidden());
    }

    @Override
    protected Object prepareAdditionalAxisContext(
            List<BlogPostVisibilityProjection> rows, Long viewerUserId) {
        return paymentGateService.checkAccessBatch(CONTENT_TYPE_BLOG_POST,
                rows.stream().map(BlogPostVisibilityProjection::id).toList(), viewerUserId,
                rows.stream().filter(row -> targetOf(row) != null)
                        .collect(java.util.stream.Collectors.toMap(
                                BlogPostVisibilityProjection::id,
                                BlogPostVisibilityResolver::targetOf)));
    }

    private static ContentGateTarget targetOf(BlogPostVisibilityProjection row) {
        if (row == null || row.id() == null) {
            return null;
        }
        if (row.scopeType() == null && row.scopeId() == null) {
            return new ContentGateTarget(row.id(), null, null);
        }
        if (row.scopeType() == null || row.scopeId() == null) {
            return null;
        }
        return "TEAM".equals(row.scopeType())
                ? new ContentGateTarget(row.id(), row.scopeId(), null)
                : "ORGANIZATION".equals(row.scopeType())
                    ? new ContentGateTarget(row.id(), null, row.scopeId()) : null;
    }

    private static boolean isScopeAdmin(BlogPostVisibilityProjection row, UserScopeRoleSnapshot snapshot) {
        if (snapshot == null || row == null || row.scopeType() == null || row.scopeId() == null) {
            return false;
        }
        String role = snapshot.roleByScope().get(
                new com.mannschaft.app.common.visibility.ScopeKey(row.scopeType(), row.scopeId()));
        if ("ADMIN".equals(role)) {
            return true;
        }
        if ("ORGANIZATION".equals(row.scopeType())) {
            role = snapshot.orgRoleByScope().get(
                    new com.mannschaft.app.common.visibility.ScopeKey(row.scopeType(), row.scopeId()));
            return "ADMIN".equals(role);
        }
        return false;
    }

    /**
     * {@link PostStatus} → {@link ContentStatus} の写像。
     *
     * <ul>
     *   <li>{@code PUBLISHED} → {@link ContentStatus#PUBLISHED}</li>
     *   <li>{@code ARCHIVED} → {@link ContentStatus#ARCHIVED}</li>
     *   <li>{@code DRAFT} / {@code PENDING_REVIEW} / {@code PENDING_SELF_REVIEW} / {@code REJECTED}
     *       → {@link ContentStatus#DRAFT}（公開前 / 取り下げ → 作成者本人のみ可視）</li>
     *   <li>{@code UNPUBLISHED}（公開後に下げた非公開・CMP-261202-1047）→ {@link ContentStatus#DRAFT}。
     *       スコープ ADMIN/DEPUTY_ADMIN の一覧には {@code BlogPostService} が別途含める（F00 は変えない）</li>
     * </ul>
     *
     * <p>論理削除 ({@code deleted_at IS NOT NULL}) は射影段階の WHERE 句で除外されるため、
     * {@link ContentStatus#DELETED} への写像は不要（実存しない ID として NOT_FOUND 扱い）。
     */
    private static ContentStatus mapStatus(PostStatus status) {
        if (status == null) {
            // fail-closed: status 不明は DRAFT 扱い (基底側で作成者のみ可視)
            return ContentStatus.DRAFT;
        }
        return switch (status) {
            case PUBLISHED -> ContentStatus.PUBLISHED;
            case ARCHIVED -> ContentStatus.ARCHIVED;
            case DRAFT, PENDING_REVIEW, PENDING_SELF_REVIEW, REJECTED, UNPUBLISHED -> ContentStatus.DRAFT;
        };
    }
}
