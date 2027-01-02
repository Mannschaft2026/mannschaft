package com.mannschaft.app.digest.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.CursorPagedResponse;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.digest.DigestErrorCode;
import com.mannschaft.app.digest.DigestMapper;
import com.mannschaft.app.digest.DigestProperties;
import com.mannschaft.app.digest.DigestScopeType;
import com.mannschaft.app.digest.DigestStatus;
import com.mannschaft.app.digest.DigestStyle;
import com.mannschaft.app.digest.event.DigestAiGenerationRequestedEvent;
import com.mannschaft.app.digest.dto.AiQuotaResponse;
import com.mannschaft.app.digest.dto.DigestDetailResponse;
import com.mannschaft.app.digest.dto.DigestEditRequest;
import com.mannschaft.app.digest.dto.DigestGenerateRequest;
import com.mannschaft.app.digest.dto.DigestGenerateResponse;
import com.mannschaft.app.digest.dto.DigestListResponse;
import com.mannschaft.app.digest.dto.DigestPublishRequest;
import com.mannschaft.app.digest.dto.DigestPublishResponse;
import com.mannschaft.app.digest.dto.DigestRegenerateRequest;
import com.mannschaft.app.digest.dto.DigestSummaryResponse;
import com.mannschaft.app.digest.dto.DigestUsageResponse;
import com.mannschaft.app.digest.dto.StaleWarningResponse;
import com.mannschaft.app.digest.entity.TimelineDigestConfigEntity;
import com.mannschaft.app.digest.entity.TimelineDigestEntity;
import com.mannschaft.app.digest.repository.TimelineDigestConfigRepository;
import com.mannschaft.app.digest.repository.TimelineDigestRepository;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * ダイジェスト生成・プレビュー・公開サービス。
 */
@Service
@Slf4j
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class DigestGenerationService {

    /** ダイジェストをブログへ書き出すのに DEPUTY_ADMIN が要する権限（F06.1。ブログへ直接書く権限と同じ）。 */
    private static final String BLOG_WRITE_PERMISSION = "MANAGE_CONTENT";

    private final TimelineDigestRepository digestRepository;
    private final TimelineDigestConfigRepository configRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final TemplateDigestGenerator templateGenerator;
    private final DigestMapper digestMapper;
    private final DigestProperties digestProperties;
    private final NameResolverService nameResolverService;
    private final TimelinePostRepository timelinePostRepository;
    private final BlogPostRepository blogPostRepository;
    private final FeatureFlagService featureFlagService;
    private final ObjectMapper objectMapper;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;

    private static final int MAX_PERIOD_DAYS = 31;
    private static final int GENERATING_TIMEOUT_MINUTES = 5;

    /**
     * ダイジェストを手動生成する。
     * AI スタイルの場合は非同期で処理し、TEMPLATE の場合は同期で即座に返す。
     *
     * @throws BusinessException 期間不正、権限不足、重複、上限到達等
     */
    @Transactional
    public DigestGenerateResponse generate(DigestGenerateRequest request, Long userId) {
        DigestScopeType scopeType = EnumInputParser.parse(DigestScopeType.class, request.getScopeType(), "scopeType");
        DigestStyle style = request.getDigestStyle() != null
                ? EnumInputParser.parse(DigestStyle.class, request.getDigestStyle(), "digestStyle")
                : DigestStyle.SUMMARY;

        // 認可根治戦役 Wave2-2C: 生成トリガー（変更系）はリクエスト先スコープの ADMIN/DEPUTY_ADMIN のみ
        // CMP-261229-0332: 非公開チームの在籍の無いロールだけの元管理者は拒否（F00 §20.2 規則 9。SYSTEM_ADMIN 免除なし）
        if (!scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(userId, request.getScopeId(), scopeType.name())) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }

        // 期間バリデーション
        validatePeriod(request.getPeriodStart(), request.getPeriodEnd());

        // 並行生成チェック
        if (digestRepository.existsByScopeTypeAndScopeIdAndStatus(
                scopeType, request.getScopeId(), DigestStatus.GENERATING)) {
            throw new BusinessException(DigestErrorCode.DIGEST_009);
        }

        // 重複チェック
        if (digestRepository.existsByScopeAndPeriodAndStatusIn(
                scopeType, request.getScopeId(),
                request.getPeriodStart(), request.getPeriodEnd(),
                List.of(DigestStatus.GENERATED, DigestStatus.PUBLISHED))) {
            throw new BusinessException(DigestErrorCode.DIGEST_007);
        }

        // AI スタイルの月次上限チェック
        if (style != DigestStyle.TEMPLATE) {
            checkAiQuota(scopeType, request.getScopeId());
        }

        // config からデフォルト値を取得
        Optional<TimelineDigestConfigEntity> config = configRepository
                .findByScopeTypeAndScopeId(scopeType, request.getScopeId());

        Long configId = config.map(c -> c.getId()).orElse(null);

        // ダイジェストレコード作成
        TimelineDigestEntity digest = TimelineDigestEntity.builder()
                .configId(configId)
                .scopeType(scopeType)
                .scopeId(request.getScopeId())
                .periodStart(request.getPeriodStart())
                .periodEnd(request.getPeriodEnd())
                .digestStyle(style)
                .status(DigestStatus.GENERATING)
                .generatingTimeoutAt(LocalDateTime.now().plusMinutes(GENERATING_TIMEOUT_MINUTES))
                .triggeredBy(userId)
                .build();

        TimelineDigestEntity saved = digestRepository.save(digest);

        if (style == DigestStyle.TEMPLATE) {
            // TEMPLATE: 同期処理
            generateTemplateDigest(saved, config.orElse(null));
        } else {
            // AI スタイル: 業務TX内ではイベント発行のみ。実際の非同期生成の起動は
            // DigestAiGenerationDispatchListener が AFTER_COMMIT 後に行う（Issue #2990 L3）。
            TimelineDigestConfigEntity cfg = config.orElse(null);
            eventPublisher.publishEvent(new DigestAiGenerationRequestedEvent(
                    saved.getId(),
                    scopeType.name(),
                    request.getScopeId(),
                    style.name(),
                    request.getCustomPromptSuffix(),
                    cfg != null ? cfg.getIncludeReactions() : true,
                    cfg != null ? cfg.getIncludePolls() : true,
                    cfg != null ? cfg.getIncludeDiffFromPrevious() : false,
                    cfg != null ? cfg.getLanguage() : "ja"
            ));
        }

        AiQuotaResponse aiQuota = buildAiQuota(scopeType, request.getScopeId());
        // 投稿数をタイムラインリポジトリから取得
        int estimatedPostCount = timelinePostRepository.findFeedByScopeType(
                PostScopeType.valueOf(scopeType.name()), request.getScopeId(), PageRequest.of(0, 10000)).size();
        return new DigestGenerateResponse(saved.getId(), saved.getStatus().name(), estimatedPostCount, aiQuota);
    }

    /**
     * ダイジェストをブログ下書きとして公開する。
     *
     * @throws BusinessException ダイジェスト不存在、ステータス不正
     */
    @Transactional
    public DigestPublishResponse publish(Long digestId, DigestPublishRequest request, Long actorUserId) {
        TimelineDigestEntity digest = digestRepository.findById(digestId)
                .orElseThrow(() -> new BusinessException(DigestErrorCode.DIGEST_011));

        // 認可根治戦役 Wave2-2C: entity 由来スコープの管理者のみ公開可（BOLA対策）。
        // ブログ記事（チーム・組織の記事）を作るため、ブログへ直接書ける者と揃え、DEPUTY_ADMIN には MANAGE_CONTENT を
        // 求める（F06.1 掲載申請フロー。CMP-261207-0832）。
        accessControlService.checkAdminOrHasDelegatedPermissionInScope(
                actorUserId, digest.getScopeId(), digest.getScopeType().name(), BLOG_WRITE_PERMISSION);

        if (digest.getStatus() != DigestStatus.GENERATED) {
            throw new BusinessException(DigestErrorCode.DIGEST_012);
        }

        // stale_warning の計算（source_post_ids の投稿の updated_at / deleted_at 検査）
        StaleWarningResponse staleWarning = calculateStaleWarning(digest);

        // blog_posts に DRAFT 状態で INSERT
        String slug = "digest-" + digestId + "-" + System.currentTimeMillis();

        BlogPostEntity.BlogPostEntityBuilder blogBuilder = BlogPostEntity.builder()
                .title(digest.getGeneratedTitle())
                .slug(slug)
                .body(digest.getGeneratedBody())
                .excerpt(digest.getGeneratedExcerpt())
                .postType(PostType.BLOG)
                .visibility(Visibility.MEMBERS_ONLY)
                .status(PostStatus.DRAFT)
                .authorId(digest.getTriggeredBy())
                .crossPostToTimeline(false);

        // スコープに応じて teamId / organizationId を設定
        if (digest.getScopeType() == DigestScopeType.TEAM) {
            blogBuilder.teamId(digest.getScopeId());
        } else if (digest.getScopeType() == DigestScopeType.ORGANIZATION) {
            blogBuilder.organizationId(digest.getScopeId());
        }

        BlogPostEntity blogPost = blogPostRepository.save(blogBuilder.build());

        // blog_post_id を digest に紐付け
        digest.setBlogPostId(blogPost.getId());
        digest.markPublished();
        digestRepository.save(digest);

        log.info("ダイジェストを公開しました: id={}, blogPostId={}, scope={}:{}",
                digestId, blogPost.getId(), digest.getScopeType(), digest.getScopeId());

        return new DigestPublishResponse(
                digestId,
                blogPost.getId(),
                blogPost.getSlug(),
                "DRAFT",
                staleWarning
        );
    }

    /**
     * ダイジェスト履歴一覧を取得する。
     *
     * <p><b>認可は呼び出し側</b>（{@code DigestController}）が共通の門 {@code ScopeContentAccessGate#checkScopeContentAccess}
     * でトランザクションの外で済ませてから呼ぶ（CMP-261124-0159。非公開チームでは正式メンバー以上だけが読める）。
     * {@code actorUserId} は門を通した閲覧者で、本メソッドは認可を持たない。署名は凍結ストア（D-3T）の照合キーに含まれるため
     * 変えない。</p>
     */
    public DigestListResponse list(String scopeType, Long scopeId, String status, Long cursor, Integer limit,
                                   Long actorUserId) {
        DigestScopeType scope = DigestScopeType.valueOf(scopeType);

        DigestStatus statusFilter = status != null ? DigestStatus.valueOf(status) : null;
        int pageLimit = limit != null ? limit : 20;

        List<TimelineDigestEntity> digests = digestRepository.findByScopeWithCursor(
                scope, scopeId, statusFilter, cursor);

        List<TimelineDigestEntity> page = digests.stream().limit(pageLimit + 1).toList();
        boolean hasNext = page.size() > pageLimit;
        List<TimelineDigestEntity> result = hasNext ? page.subList(0, pageLimit) : page;

        List<DigestSummaryResponse> data = result.stream()
                .map(digestMapper::toSummaryResponse)
                .toList();

        String nextCursor = hasNext && !result.isEmpty()
                ? result.get(result.size() - 1).getId().toString()
                : null;

        CursorPagedResponse.CursorMeta meta = new CursorPagedResponse.CursorMeta(nextCursor, hasNext, pageLimit);
        AiQuotaResponse aiQuota = buildAiQuota(scope, scopeId);

        return new DigestListResponse(data, meta, aiQuota);
    }

    /**
     * ダイジェストの所属スコープ（entity 由来。認可の判定材料。BOLA 対策でリクエストの申告値を使わない）。
     *
     * @throws BusinessException 不在なら DIGEST_011（404）
     */
    public DigestScope findDigestScope(Long digestId) {
        TimelineDigestEntity digest = digestRepository.findById(digestId)
                .orElseThrow(() -> new BusinessException(DigestErrorCode.DIGEST_011));
        return new DigestScope(digest.getScopeType().name(), digest.getScopeId());
    }

    /** ダイジェストの所属スコープ（{@link #findDigestScope} の戻り値。Entity をドメイン外へ出さない）。 */
    public record DigestScope(String scopeType, Long scopeId) {
    }

    /**
     * ダイジェスト詳細を取得する。
     *
     * <p><b>認可は呼び出し側</b>（{@code DigestController}）が {@link #findDigestScope} の entity 由来スコープで
     * 共通の門を通してから呼ぶ（CMP-261124-0159。トランザクションの外で判定する）。本メソッドは認可を持たない。</p>
     */
    public DigestDetailResponse getDetail(Long digestId) {
        TimelineDigestEntity digest = digestRepository.findById(digestId)
                .orElseThrow(() -> new BusinessException(DigestErrorCode.DIGEST_011));
        return digestMapper.toDetailResponse(digest);
    }

    /**
     * ダイジェストを破棄する（GENERATED のみ）。
     */
    @Transactional
    public DigestDetailResponse discard(Long digestId, Long actorUserId) {
        TimelineDigestEntity digest = digestRepository.findById(digestId)
                .orElseThrow(() -> new BusinessException(DigestErrorCode.DIGEST_011));

        // 認可根治戦役 Wave2-2C: entity 由来スコープの ADMIN/DEPUTY_ADMIN のみ破棄可（BOLA対策）
        accessControlService.checkAdminOrAbove(actorUserId, digest.getScopeId(), digest.getScopeType().name());

        if (digest.getStatus() != DigestStatus.GENERATED) {
            throw new BusinessException(DigestErrorCode.DIGEST_012);
        }

        TimelineDigestEntity discarded = digest.toBuilder()
                .status(DigestStatus.DISCARDED)
                .build();
        digestRepository.save(discarded);

        log.info("ダイジェストを破棄しました: id={}", digestId);
        return digestMapper.toDetailResponse(discarded);
    }

    /**
     * ダイジェストを再生成する。元のダイジェストは DISCARDED に遷移する。
     */
    @Transactional
    public DigestGenerateResponse regenerate(Long digestId, DigestRegenerateRequest request, Long userId) {
        TimelineDigestEntity original = digestRepository.findById(digestId)
                .orElseThrow(() -> new BusinessException(DigestErrorCode.DIGEST_011));

        // 認可根治戦役 Wave2-2C: entity 由来スコープの ADMIN/DEPUTY_ADMIN のみ再生成可（BOLA対策）
        accessControlService.checkAdminOrAbove(userId, original.getScopeId(), original.getScopeType().name());

        if (original.getStatus() != DigestStatus.GENERATED && original.getStatus() != DigestStatus.FAILED) {
            throw new BusinessException(DigestErrorCode.DIGEST_013);
        }

        // 並行生成チェック
        if (digestRepository.existsByScopeTypeAndScopeIdAndStatus(
                original.getScopeType(), original.getScopeId(), DigestStatus.GENERATING)) {
            throw new BusinessException(DigestErrorCode.DIGEST_009);
        }

        DigestStyle newStyle = request.getDigestStyle() != null
                ? EnumInputParser.parse(DigestStyle.class, request.getDigestStyle(), "digestStyle")
                : original.getDigestStyle();

        // AI スタイルの月次上限チェック
        if (newStyle != DigestStyle.TEMPLATE) {
            checkAiQuota(original.getScopeType(), original.getScopeId());
        }

        // 元のダイジェストを DISCARDED に遷移
        TimelineDigestEntity discarded = original.toBuilder()
                .status(DigestStatus.DISCARDED)
                .build();
        digestRepository.save(discarded);

        // 新しいダイジェストを作成
        TimelineDigestEntity newDigest = TimelineDigestEntity.builder()
                .configId(original.getConfigId())
                .scopeType(original.getScopeType())
                .scopeId(original.getScopeId())
                .periodStart(original.getPeriodStart())
                .periodEnd(original.getPeriodEnd())
                .digestStyle(newStyle)
                .status(DigestStatus.GENERATING)
                .generatingTimeoutAt(LocalDateTime.now().plusMinutes(GENERATING_TIMEOUT_MINUTES))
                .triggeredBy(userId)
                .build();

        TimelineDigestEntity saved = digestRepository.save(newDigest);

        Optional<TimelineDigestConfigEntity> config = configRepository
                .findByScopeTypeAndScopeId(original.getScopeType(), original.getScopeId());

        if (newStyle == DigestStyle.TEMPLATE) {
            generateTemplateDigest(saved, config.orElse(null));
        } else {
            // 業務TX内ではイベント発行のみ（AFTER_COMMIT 後に起動・Issue #2990 L3）
            TimelineDigestConfigEntity cfg = config.orElse(null);
            eventPublisher.publishEvent(new DigestAiGenerationRequestedEvent(
                    saved.getId(),
                    original.getScopeType().name(),
                    original.getScopeId(),
                    newStyle.name(),
                    request.getCustomPromptSuffix(),
                    cfg != null ? cfg.getIncludeReactions() : true,
                    cfg != null ? cfg.getIncludePolls() : true,
                    cfg != null ? cfg.getIncludeDiffFromPrevious() : false,
                    cfg != null ? cfg.getLanguage() : "ja"
            ));
        }

        AiQuotaResponse aiQuota = buildAiQuota(original.getScopeType(), original.getScopeId());
        log.info("ダイジェストを再生成しました: originalId={}, newId={}", digestId, saved.getId());
        return new DigestGenerateResponse(saved.getId(), saved.getStatus().name(), null, aiQuota);
    }

    /**
     * ダイジェストのインライン編集（GENERATED のみ）。
     */
    @Transactional
    public DigestDetailResponse edit(Long digestId, DigestEditRequest request, Long actorUserId) {
        TimelineDigestEntity digest = digestRepository.findById(digestId)
                .orElseThrow(() -> new BusinessException(DigestErrorCode.DIGEST_011));

        // 認可根治戦役 Wave2-2C: entity 由来スコープの ADMIN/DEPUTY_ADMIN のみ編集可（BOLA対策）
        accessControlService.checkAdminOrAbove(actorUserId, digest.getScopeId(), digest.getScopeType().name());

        if (digest.getStatus() != DigestStatus.GENERATED) {
            throw new BusinessException(DigestErrorCode.DIGEST_012);
        }

        TimelineDigestEntity.TimelineDigestEntityBuilder builder = digest.toBuilder();
        if (request.getGeneratedTitle() != null) {
            if (request.getGeneratedTitle().length() > 200) {
                throw new BusinessException(DigestErrorCode.DIGEST_018);
            }
            builder.generatedTitle(request.getGeneratedTitle());
        }
        if (request.getGeneratedBody() != null) {
            builder.generatedBody(request.getGeneratedBody());
        }
        if (request.getGeneratedExcerpt() != null) {
            if (request.getGeneratedExcerpt().length() > 500) {
                throw new BusinessException(DigestErrorCode.DIGEST_019);
            }
            builder.generatedExcerpt(request.getGeneratedExcerpt());
        }

        TimelineDigestEntity updated = digestRepository.save(builder.build());
        log.info("ダイジェストを編集しました: id={}", digestId);
        return digestMapper.toDetailResponse(updated);
    }

    /**
     * AI API 利用量統計を取得する（SYSTEM_ADMIN 用）。
     */
    public DigestUsageResponse getUsage(String period) {
        String effectivePeriod = period != null ? period : "30d";
        log.info("AI 利用量統計を取得: period={}", effectivePeriod);

        // ステータス別のダイジェスト件数をDB側で集計（全件ロードを回避）
        long generated = digestRepository.countByStatus(DigestStatus.GENERATED);
        long published = digestRepository.countByStatus(DigestStatus.PUBLISHED);
        long discarded = digestRepository.countByStatus(DigestStatus.DISCARDED);
        long failed    = digestRepository.countByStatus(DigestStatus.FAILED);
        long totalDigests = generated + published + discarded + failed;

        Map<String, Long> byStatus = new HashMap<>();
        byStatus.put("generated", generated);
        byStatus.put("published", published);
        byStatus.put("discarded", discarded);
        byStatus.put("failed", failed);

        // 将来実装: トークン使用量・コスト概算はAI API統合後に実装
        return new DigestUsageResponse(
                effectivePeriod,
                totalDigests,
                byStatus,
                0,
                0,
                0,
                new ArrayList<>()
        );
    }

    // ========================================
    // Private methods
    // ========================================

    /**
     * 期間バリデーション。
     */
    private void validatePeriod(LocalDateTime periodStart, LocalDateTime periodEnd) {
        if (periodStart.isAfter(periodEnd)) {
            throw new BusinessException(DigestErrorCode.DIGEST_001);
        }
        if (Duration.between(periodStart, periodEnd).toDays() > MAX_PERIOD_DAYS) {
            throw new BusinessException(DigestErrorCode.DIGEST_001);
        }
    }

    /**
     * AI 生成枠チェック。
     */
    private void checkAiQuota(DigestScopeType scopeType, Long scopeId) {
        LocalDateTime monthStart = YearMonth.now().atDay(1).atStartOfDay();
        long used = digestRepository.countAiDigestsInMonth(
                scopeType, scopeId,
                List.of(DigestStatus.GENERATED, DigestStatus.PUBLISHED, DigestStatus.GENERATING),
                monthStart);

        if (used >= digestProperties.getMonthlyLimitPerScope()) {
            throw new BusinessException(DigestErrorCode.DIGEST_008);
        }
    }

    /**
     * AI クォータレスポンスを構築する。
     */
    private AiQuotaResponse buildAiQuota(DigestScopeType scopeType, Long scopeId) {
        LocalDateTime monthStart = YearMonth.now().atDay(1).atStartOfDay();
        long used = digestRepository.countAiDigestsInMonth(
                scopeType, scopeId,
                List.of(DigestStatus.GENERATED, DigestStatus.PUBLISHED, DigestStatus.GENERATING),
                monthStart);

        int limit = digestProperties.getMonthlyLimitPerScope();
        boolean enabled = featureFlagService.isEnabled("FEATURE_DIGEST_AI");
        return new AiQuotaResponse(enabled, used, limit, Math.max(0, limit - used));
    }

    /**
     * stale_warning を計算する。source_post_ids の投稿の updated_at / deleted_at を検査する。
     */
    private StaleWarningResponse calculateStaleWarning(TimelineDigestEntity digest) {
        if (digest.getSourcePostIds() == null || digest.getSourcePostIds().isBlank()) {
            return new StaleWarningResponse(0, 0);
        }

        try {
            List<Long> postIds = objectMapper.readValue(digest.getSourcePostIds(),
                    new TypeReference<List<Long>>() {});

            if (postIds.isEmpty()) {
                return new StaleWarningResponse(0, 0);
            }

            List<TimelinePostEntity> posts = timelinePostRepository.findAllById(postIds);
            LocalDateTime generatedAt = digest.getCreatedAt();

            int editedCount = 0;
            int deletedCount = 0;

            // 存在しない ID は削除済みとみなす
            deletedCount += (int) (postIds.size() - posts.size());

            for (TimelinePostEntity post : posts) {
                // 更新日時がダイジェスト生成後の場合は編集済み
                if (post.getUpdatedAt() != null && post.getUpdatedAt().isAfter(generatedAt)) {
                    editedCount++;
                }
            }

            return new StaleWarningResponse(editedCount, deletedCount);
        } catch (Exception e) {
            log.warn("stale_warning の計算に失敗: digestId={}, error={}", digest.getId(), e.getMessage());
            return new StaleWarningResponse(0, 0);
        }
    }

    /**
     * TEMPLATE スタイルのダイジェストを同期生成する。
     */
    private void generateTemplateDigest(TimelineDigestEntity digest, TimelineDigestConfigEntity config) {
        // タイムラインから実際の投稿データを取得
        var timelinePosts = timelinePostRepository.findFeedByScopeType(
                PostScopeType.valueOf(digest.getScopeType().name()), digest.getScopeId(), PageRequest.of(0, 1000));
        // 期間内の投稿のみフィルタ
        var filteredPosts = timelinePosts.stream()
                .filter(p -> p.getCreatedAt() != null
                        && !p.getCreatedAt().isBefore(digest.getPeriodStart())
                        && !p.getCreatedAt().isAfter(digest.getPeriodEnd()))
                .toList();

        List<Map<String, Object>> posts = new ArrayList<>();
        for (var post : filteredPosts) {
            Map<String, Object> postMap = new HashMap<>();
            postMap.put("id", post.getId());
            postMap.put("content", post.getContent());
            postMap.put("createdAt", post.getCreatedAt());
            postMap.put("userId", post.getUserId());
            posts.add(postMap);
        }

        String scopeName = nameResolverService.resolveScopeName(digest.getScopeType().name(), digest.getScopeId());

        TemplateDigestGenerator.TemplateResult result = templateGenerator.generate(
                scopeName, digest.getPeriodStart(), digest.getPeriodEnd(), posts);

        TimelineDigestEntity generated = digest.toBuilder()
                .status(DigestStatus.GENERATED)
                .generatedTitle(result.title())
                .generatedBody(result.body())
                .generatedExcerpt(result.excerpt())
                .postCount(posts.size())
                .build();
        digestRepository.save(generated);
    }

}
