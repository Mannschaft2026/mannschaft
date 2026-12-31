package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsMapper;
import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.dto.BlogPostResponse;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.media.BlogBodyMediaResolver;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.cms.visibility.BlogPostVisibilityResolver;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.quota.StorageScopeType;
import com.mannschaft.app.payment.constant.ContentGateType;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.payment.service.ContentGateAccessService;
import com.mannschaft.app.payment.service.PaymentGateService;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** preview 専用の非トランザクション読取。F00/課金/署名を記事の更新 TX に含めない。 */
@Service
@RequiredArgsConstructor
public class BlogPostPreviewService {
    private final BlogPostRepository postRepository;
    private final CmsMapper cmsMapper;
    private final BlogPostVisibilityResolver visibilityResolver;
    private final PaymentGateService paymentGateService;
    private final BlogBodyMediaResolver bodyMediaResolver;
    private final ContentGateAccessService contentGateAccessService;
    /** 退会者の作者 ID を応答から外す実在照会（CMP-261218-1621。本クラスは取引を持たないので auth を直接呼べる）。 */
    private final com.mannschaft.app.auth.service.UserStatusLookupService userStatusLookupService;

    /** 本文や署名を作らず最新実在・実 scope・F00・strict 課金を確認する。 */
    public PreviewMetadata getPreviewMetadata(Long id, Long viewerId) {
        return metadata(find(id), viewerId, null);
    }

    /**
     * {@link #getPreviewMetadata} の委任版。記事の所有スコープでの閲覧者の役割を委任役割（"MEMBER" / "SUPPORTER"）に差し替えて F00 を評価する
     * （組織告知の宛先チームのメンバーへの本文プレビュー委任。ALIC-1 §2.3）。課金・状態・所有スコープ照合は通常版と共通。
     * 呼び出しは {@code AnnouncementPreviewSourceService} に限る。
     */
    public PreviewMetadata getPreviewMetadataDelegated(Long id, Long viewerId, String delegatedRole) {
        return metadata(find(id), viewerId, requireDelegatedRole(delegatedRole));
    }

    /**
     * 組織告知の一覧用の一括版。{@link #getPreviewMetadata} が 404 にならない組織ブログの ID だけを返す
     * （strict 課金で HIDDEN は管理者・システム管理者でも除外し、F00 は strict 課金結果を使って一括評価する。
     * 課金・F00 とも SQL 本数は記事の数に比例しない）。
     */
    public Set<Long> filterPreviewReadable(Collection<Long> ids, Long viewerId, Long organizationId) {
        return classifyPreviewReadable(ids, viewerId, organizationId).keySet();
    }

    /**
     * {@link #filterPreviewReadable} と同じ判定（同じ SQL）で、読める記事ごとに元ブログの課金が満たされているか
     * （{@code GateCheckResponse#isAccessible}）を返す（CMP-261231-1620 AC-1620-15。組織一覧で元ブログ課金 LOCKED の行の
     * 抜粋を伏せるため）。管理者の素通しは含めない（呼び出し側が記事の所有スコープの ADMIN かで決める）。
     *
     * @return 読める記事 ID → 課金が満たされているか（入力順）
     */
    public Map<Long, Boolean> classifyPreviewReadable(Collection<Long> ids, Long viewerId, Long organizationId) {
        if (ids == null || ids.isEmpty()) return Map.of();
        List<Long> distinct = ids.stream().filter(Objects::nonNull).distinct().toList();
        Map<Long, ContentGateTarget> targets = new LinkedHashMap<>();
        distinct.forEach(id -> targets.put(id, new ContentGateTarget(id, null, organizationId)));
        Map<Long, GateCheckResponse> gates = paymentGateService.checkAccessBatchForPreview(
                ContentGateType.POST, distinct, viewerId, targets);
        if (gates == null) return Map.of();
        // 課金 HIDDEN（タイトルも隠す）は管理者でも除外する（プレビューは管理者バイパスより先に 404）。結果に無い記事も除外。
        List<Long> titleVisible = titleVisible(distinct, gates);
        if (titleVisible.isEmpty()) return Map.of();
        Set<Long> readable = visibilityResolver.filterAccessibleForPreview(titleVisible, viewerId, gates);
        Map<Long, Boolean> result = new LinkedHashMap<>();
        titleVisible.stream().filter(readable::contains).forEach(id -> result.put(id, gates.get(id).isAccessible()));
        return result;
    }

    /**
     * ダッシュボードの告知の元ブログを一括で判定するための材料を読む（CMP-261231-1620）。記事は ID の集合で 1 回読み、
     * <b>記事自身の</b> {@code team_id}／{@code organization_id} から課金の対象を作って strict 課金を 1 回で判定する
     * （単票の {@link #getPreviewMetadata} と同じ対象。所有スコープが混ざっても SQL は増えない）。
     * 単票で 404 になる記事（不在・論理削除・所有スコープが両方 null／両方あり・個人ブログ）は {@link PreviewBatch#scopes} に現れない。
     *
     * @return 判定材料。課金の一括判定が null を返したときは {@link PreviewBatch#gateUnavailable()} が true（呼び出し側は fail-closed）
     */
    public PreviewBatch loadPreviewBatch(Collection<Long> ids, Long viewerId) {
        if (ids == null || ids.isEmpty()) return new PreviewBatch(viewerId, Map.of(), Map.of(), false);
        List<Long> distinct = ids.stream().filter(Objects::nonNull).distinct().toList();
        Map<Long, PostScope> scopes = new LinkedHashMap<>();
        Map<Long, ContentGateTarget> targets = new LinkedHashMap<>();
        for (BlogPostEntity entity : postRepository.findAllById(distinct)) {
            if ((entity.getTeamId() == null) == (entity.getOrganizationId() == null) || entity.getUserId() != null) {
                continue;
            }
            scopes.put(entity.getId(), new PostScope(entity.getTeamId() != null ? "TEAM" : "ORGANIZATION",
                    entity.getTeamId() != null ? entity.getTeamId() : entity.getOrganizationId()));
            targets.put(entity.getId(), new ContentGateTarget(entity.getId(), entity.getTeamId(), entity.getOrganizationId()));
        }
        if (scopes.isEmpty()) return new PreviewBatch(viewerId, Map.of(), Map.of(), false);
        Map<Long, GateCheckResponse> gates = paymentGateService.checkAccessBatchForPreview(
                ContentGateType.POST, List.copyOf(scopes.keySet()), viewerId, targets);
        if (gates == null) return new PreviewBatch(viewerId, scopes, Map.of(), true);
        return new PreviewBatch(viewerId, scopes, gates, false);
    }

    /**
     * 判定材料 {@code batch} のうち、閲覧者本人の役割で F00 を満たし、課金 HIDDEN でない記事の ID を返す
     * （単票 {@link #getPreviewMetadata} が 404 にしない記事。課金 LOCKED かどうかは {@link PreviewBatch#paywallSatisfied} で見る）。
     */
    public Set<Long> filterPreviewReadable(PreviewBatch batch, Collection<Long> ids) {
        List<Long> candidates = candidates(batch, ids);
        if (candidates.isEmpty()) return Set.of();
        return visibilityResolver.filterAccessibleForPreview(candidates, batch.viewerId(), batch.gates());
    }

    /**
     * {@link #filterPreviewReadable(PreviewBatch, Collection)} の委任版（{@link #getPreviewMetadataDelegated} と同じ判定を一括で）。
     * 呼び出しは {@code AnnouncementPreviewSourceService} に限る（ArchUnit F02）。
     */
    public Set<Long> filterPreviewReadableDelegated(PreviewBatch batch, Collection<Long> ids, String delegatedRole) {
        String role = requireDelegatedRole(delegatedRole);
        List<Long> candidates = candidates(batch, ids);
        if (candidates.isEmpty()) return Set.of();
        return visibilityResolver.filterAccessibleForPreviewDelegated(candidates, batch.viewerId(), batch.gates(), role);
    }

    /** 材料に載っていて（単票で 404 にならない記事）、課金 HIDDEN でない記事。 */
    private static List<Long> candidates(PreviewBatch batch, Collection<Long> ids) {
        if (batch == null || batch.gateUnavailable() || ids == null || ids.isEmpty()) return List.of();
        List<Long> known = ids.stream().filter(Objects::nonNull).distinct()
                .filter(batch.scopes()::containsKey).toList();
        return titleVisible(known, batch.gates());
    }

    private static List<Long> titleVisible(List<Long> ids, Map<Long, GateCheckResponse> gates) {
        return ids.stream().filter(id -> {
            GateCheckResponse gate = gates.get(id);
            return gate != null && !gate.isTitleHidden();
        }).toList();
    }

    /**
     * FULL の時だけ本文を取得し、認可済み実 scope に束縛して署名する。
     * LOCKED のときは本文を除いた記事と、ロックの原因になった POST ゲートの判定結果（{@link PreviewBody#lockGate}）を返す。
     */
    public PreviewBody getPreviewById(Long id, Long viewerId, String scopeType, Long scopeId) {
        return previewById(id, viewerId, scopeType, scopeId, null);
    }

    /** {@link #getPreviewById} の委任版（{@link #getPreviewMetadataDelegated} と同じ委任役割で評価する）。 */
    public PreviewBody getPreviewByIdDelegated(Long id, Long viewerId, String scopeType, Long scopeId,
                                               String delegatedRole) {
        return previewById(id, viewerId, scopeType, scopeId, requireDelegatedRole(delegatedRole));
    }

    private PreviewBody previewById(Long id, Long viewerId, String scopeType, Long scopeId,
                                    String delegatedRole) {
        BlogPostEntity entity = find(id);
        PreviewMetadata metadata = metadata(entity, viewerId, delegatedRole);
        if (!metadata.scopeType().equals(scopeType) || !Objects.equals(metadata.scopeId(), scopeId)) throw notFound();
        // 退会者（users 行なし・論理削除済み・ID 0）の scope.authorId は返さない（CMP-261218-1621。照会の例外は伝播）
        BlogPostResponse dto = BlogPostWithdrawnUserIds.hide(userStatusLookupService,
                List.of(cmsMapper.toBlogPostResponse(entity).withAccessState(metadata.accessState()))).get(0);
        var content = dto.getContent();
        if ("LOCKED".equals(metadata.accessState())) {
            BlogPostResponse locked = content == null ? dto : dto.toBuilder().content(
                    new BlogPostResponse.BlogPostContentDto(content.title(), content.slug(), null, null, null)).build();
            return new PreviewBody(locked, metadata.lockGate());
        }
        if (content == null || content.body() == null) return new PreviewBody(dto, null);
        String body = bodyMediaResolver.resolveBodyForPreview(content.body(), StorageScopeType.valueOf(scopeType),
                scopeId, id);
        if (body == null || body.equals(content.body())) return new PreviewBody(dto, null);
        return new PreviewBody(dto.toBuilder().content(new BlogPostResponse.BlogPostContentDto(
                content.title(), content.slug(), body, content.excerpt(), content.coverImageUrl())).build(), null);
    }

    private static String requireDelegatedRole(String delegatedRole) {
        if (delegatedRole == null || delegatedRole.isBlank()) {
            throw new IllegalArgumentException("delegatedRole must not be blank");
        }
        return delegatedRole;
    }

    private PreviewMetadata metadata(BlogPostEntity entity, Long viewerId, String delegatedRole) {
        if ((entity.getTeamId() == null) == (entity.getOrganizationId() == null) || entity.getUserId() != null) throw notFound();
        var target = new ContentGateTarget(entity.getId(), entity.getTeamId(), entity.getOrganizationId());
        var gate = Objects.requireNonNull(paymentGateService.checkAccessForPreview(ContentGateType.POST, entity.getId(),
                viewerId, target), "preview 課金結果が null です");
        if (gate.isTitleHidden()) throw notFound();
        if (delegatedRole == null) {
            visibilityResolver.assertCanViewForPreview(entity.getId(), viewerId, gate);
        } else {
            visibilityResolver.assertCanViewForPreviewDelegated(entity.getId(), viewerId, gate, delegatedRole);
        }
        // 管理者の素通しは gate-check（ContentGateAccessService#check）と同じ範囲に揃える: SYSTEM_ADMIN と記事の所有スコープの
        // ADMIN（DEPUTY_ADMIN は含めない）。揃えないと、gate-check では素通しの管理者にプレビューだけ LOCKED と購入ボタンを出してしまう。
        // 宛先チームの ADMIN（委任経路）は記事の所有スコープ＝組織の ADMIN ではないので素通ししない（M2）。CMP-261205-0005。
        boolean full = gate.isAccessible() || contentGateAccessService.bypassesPaywall(viewerId, target);
        return new PreviewMetadata(entity.getTeamId() != null ? "TEAM" : "ORGANIZATION",
                entity.getTeamId() != null ? entity.getTeamId() : entity.getOrganizationId(), entity.getSlug(),
                full ? "FULL" : "LOCKED", full ? null : gate);
    }

    private BlogPostEntity find(Long id) {
        return postRepository.findById(id).orElseThrow(BlogPostPreviewService::notFound);
    }
    private static BusinessException notFound() {
        return new BusinessException(CmsErrorCode.POST_NOT_FOUND);
    }
    /**
     * preview の判定結果。
     *
     * @param lockGate {@code accessState=LOCKED} のときだけ、ロックの原因になった POST ゲートの判定結果
     *                 （titleHidden=false が確定済み。購入導線の表示用。CMP-261205-0005）。FULL のときは null。
     */
    public record PreviewMetadata(String scopeType, Long scopeId, String slug, String accessState,
                                  GateCheckResponse lockGate) {}

    /**
     * preview の本文取得結果。
     *
     * @param post     記事（LOCKED のときは本文・抜粋・カバーを除いたもの）
     * @param lockGate {@code post.accessState=LOCKED} のときだけ、ロックの原因になった POST ゲートの判定結果。FULL のときは null
     */
    public record PreviewBody(BlogPostResponse post, GateCheckResponse lockGate) {}

    /**
     * 記事の所有スコープ。
     *
     * @param scopeType "TEAM" / "ORGANIZATION"
     */
    public record PostScope(String scopeType, Long scopeId) {}

    /**
     * ダッシュボードの告知の元ブログの一括判定の材料（{@link #loadPreviewBatch}）。
     *
     * @param scopes          単票で 404 にならない記事 → 所有スコープ
     * @param gates           記事 → strict 課金の判定結果（結果に無い記事は評価不能）
     * @param gateUnavailable 課金の一括判定が null を返した（呼び出し側は元がブログの告知を出さない。fail-closed）
     */
    public record PreviewBatch(Long viewerId, Map<Long, PostScope> scopes, Map<Long, GateCheckResponse> gates,
                               boolean gateUnavailable) {

        /** 元ブログの課金が満たされているか（管理者の素通しは含めない）。材料に無い・判定不能は false。 */
        public boolean paywallSatisfied(Long postId) {
            GateCheckResponse gate = gates.get(postId);
            return gate != null && gate.isAccessible();
        }
    }
}
