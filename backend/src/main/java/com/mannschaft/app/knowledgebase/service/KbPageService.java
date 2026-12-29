package com.mannschaft.app.knowledgebase.service;

import com.mannschaft.app.supportaccess.context.SupportAccessContextHolder;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.knowledgebase.KnowledgeBaseErrorCode;
import com.mannschaft.app.knowledgebase.KnowledgeBaseMapper;
import com.mannschaft.app.knowledgebase.PageAccessLevel;
import com.mannschaft.app.knowledgebase.PageStatus;
import com.mannschaft.app.knowledgebase.dto.KbPageResponse;
import com.mannschaft.app.knowledgebase.dto.KbPageSummaryResponse;
import com.mannschaft.app.knowledgebase.entity.KbPageEntity;
import com.mannschaft.app.knowledgebase.entity.KbPagePinEntity;
import com.mannschaft.app.knowledgebase.entity.KbPageRevisionEntity;
import com.mannschaft.app.knowledgebase.entity.KbTemplateEntity;
import com.mannschaft.app.knowledgebase.repository.KbPageFavoriteRepository;
import com.mannschaft.app.knowledgebase.repository.KbPagePinRepository;
import com.mannschaft.app.knowledgebase.repository.KbPageQueryRepository;
import com.mannschaft.app.knowledgebase.repository.KbPageRepository;
import com.mannschaft.app.knowledgebase.repository.KbPageRevisionRepository;
import com.mannschaft.app.knowledgebase.repository.KbScopeLockRepository;
import com.mannschaft.app.knowledgebase.repository.KbTemplateRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * ナレッジベースページサービス。
 * ページのCRUD・階層操作・公開/アーカイブを担当する。
 */
@Slf4j
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class KbPageService {

    /** Valkeyビューカウント重複除外TTL（5分） */
    private static final Duration VIEW_DEDUP_TTL = Duration.ofMinutes(5);

    /** Valkeyビューカウントキープレフィックス */
    private static final String VIEW_KEY_PREFIX = "mannschaft:kb:view:";

    /** リビジョン保持上限 */
    private static final int MAX_REVISIONS = 30;

    /** 階層深さ上限 */
    private static final int MAX_DEPTH = 10;

    private final KbPageRepository pageRepository;
    private final KbPageRevisionRepository revisionRepository;
    private final KbPageQueryRepository pageQueryRepository;
    private final KbPagePinRepository pagePinRepository;
    private final KbPageFavoriteRepository pageFavoriteRepository;
    private final KbTemplateRepository templateRepository;
    private final StringRedisTemplate stringRedisTemplate;
    private final KbScopeLockRepository scopeLockRepository;
    private final KnowledgeBaseMapper mapper;

    // ========================================
    // Request レコード型
    // ========================================

    public record CreateKbPageRequest(
            String title,
            String slug,
            String body,
            String icon,
            PageAccessLevel accessLevel,
            Long parentId,
            Long templateId
    ) {}

    public record UpdateKbPageRequest(
            String title,
            String body,
            String icon,
            PageAccessLevel accessLevel,
            Long version
    ) {}

    // ========================================
    // 参照系
    // ========================================

    /**
     * ページツリーを取得する（閲覧できるページだけ。親が見えない子も返す）。
     */
    public List<KbPageSummaryResponse> getPageTree(String scopeType, Long scopeId, boolean admin) {
        return pageRepository.findByScopeTypeAndScopeIdAndDeletedAtIsNullOrderByPathAsc(scopeType, scopeId).stream()
                .filter(p -> KbAccessGuard.isVisible(p, admin))
                .map(mapper::toSummaryResponse)
                .toList();
    }

    /**
     * ページを取得する。閲覧できないページは KB_002。閲覧数は同じ人の 5 分以内の再閲覧を除いて加算する。
     */
    @Transactional
    public KbPageResponse getPage(Long pageId, String scopeType, Long scopeId, Long userId, boolean admin) {
        KbPageEntity page = findPageByIdAndScope(pageId, scopeType, scopeId);
        if (!KbAccessGuard.isVisible(page, admin)) {
            throw new BusinessException(KnowledgeBaseErrorCode.KB_002);
        }

        int viewCount = page.getViewCount();
        // F10.9 サポート閲覧中は、閲覧数の加算（DB・Valkey の重複除外キーとも）を行わない（本人の統計を汚さない）。
        if (!SupportAccessContextHolder.isActive()) {
            // Valkeyで5分間重複除外
            String viewKey = VIEW_KEY_PREFIX + pageId + ":" + userId;
            Boolean isNew = stringRedisTemplate.opsForValue().setIfAbsent(viewKey, "1", VIEW_DEDUP_TTL);
            if (Boolean.TRUE.equals(isNew)) {
                pageRepository.incrementViewCount(pageId);
                viewCount++;
            }
        }

        return mapper.toResponse(page, viewCount,
                pagePinRepository.findByKbPageIdAndScopeTypeAndScopeId(pageId, scopeType, scopeId).isPresent(),
                pageFavoriteRepository.findByKbPageIdAndUserId(pageId, userId).isPresent());
    }

    // ========================================
    // 更新系
    // ========================================

    /**
     * ページを作成する。slug を省略すると題名から採番する（F06.5 §3）。
     */
    @Transactional
    public KbPageResponse createPage(String scopeType, Long scopeId, Long createdBy, CreateKbPageRequest req) {
        // slug の「確認 → 保存」を同じスコープで直列化する（ほかの読み取りより先に取ること）
        if (!scopeLockRepository.lockUntilTransactionEnds(scopeType, scopeId)) {
            throw new BusinessException(KnowledgeBaseErrorCode.KB_013);
        }
        String slug = resolveSlug(req, scopeType, scopeId);

        // 親ページの存在確認と深さ計算（BOLA是正: 親IDは同一scope内でのみ解決する。
        // findByIdAndDeletedAtIsNull のみだと他team/orgの親ページIDにぶら下げられてしまう）
        KbPageEntity parentPage = null;
        int depth = 0;
        if (req.parentId() != null) {
            parentPage = findPageByIdAndScope(req.parentId(), scopeType, scopeId);
            depth = parentPage.getDepth() + 1;
            if (depth > MAX_DEPTH) {
                throw new BusinessException(KnowledgeBaseErrorCode.KB_004);
            }
        }

        // テンプレートからbodyを取得（BOLA是正: SYSTEM テンプレートは全scope共通で利用可だが、
        // scope固有テンプレートは同一scopeのものしか流用できない。KbTemplateService#findTemplateByIdAndScope
        // と同じ束縛ロジック）
        String body = req.body();
        if (req.templateId() != null && body == null) {
            KbTemplateEntity template = templateRepository.findById(req.templateId())
                    .orElseThrow(() -> new BusinessException(KnowledgeBaseErrorCode.KB_010));
            if (template.getDeletedAt() != null) {
                throw new BusinessException(KnowledgeBaseErrorCode.KB_010);
            }
            if (!Boolean.TRUE.equals(template.getIsSystem())
                    && (!scopeType.equals(template.getScopeType()) || !scopeId.equals(template.getScopeId()))) {
                throw new BusinessException(KnowledgeBaseErrorCode.KB_010);
            }
            body = template.getBody();
        }

        KbPageEntity.KbPageEntityBuilder builder = KbPageEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .parent(parentPage)
                .depth(depth)
                .title(req.title())
                .slug(slug)
                .body(body)
                .icon(req.icon() == null || req.icon().isEmpty() ? null : req.icon())
                .accessLevel(req.accessLevel() != null ? req.accessLevel() : PageAccessLevel.ALL_MEMBERS)
                .status(PageStatus.DRAFT)
                .createdBy(createdBy)
                .path("/0"); // 仮のpath、save後に更新

        KbPageEntity saved = pageRepository.save(builder.build());

        // path設定: save後にIDが確定するので更新
        String path;
        if (parentPage == null) {
            path = "/" + saved.getId();
        } else {
            path = parentPage.getPath() + "/" + saved.getId();
        }

        // save 後にIDが確定するので managed entity のままミューテートして UPDATE する
        saved.updatePath(path);
        KbPageResponse response = saveAndRespond(saved);

        log.info("KBページを作成しました: id={}, slug={}, scope={}/{}", response.id(), slug, scopeType, scopeId);
        return response;
    }

    /**
     * ページを更新する。
     * PUBLISHEDの場合はリビジョン保存、版数30超過時は最古版を削除する。
     */
    @Transactional
    public KbPageResponse updatePage(Long pageId, String scopeType, Long scopeId, Long userId,
                                     UpdateKbPageRequest req) {
        KbPageEntity page = findPageByIdAndScope(pageId, scopeType, scopeId);

        // 楽観的ロック確認
        if (!page.getVersion().equals(req.version())) {
            throw new BusinessException(KnowledgeBaseErrorCode.KB_006);
        }

        // PUBLISHEDの場合、現在内容をリビジョンとして保存
        if (page.getStatus() == PageStatus.PUBLISHED) {
            saveRevision(page, userId);
        }

        // findById で取得した managed entity を直接ミューテートして UPDATE する
        // （toBuilder().build() は BaseEntity の id を引き継がず INSERT 化する欠陥があるため使用禁止）
        page.applyUpdate(req.title(), req.body(), req.icon(), req.accessLevel(), userId);

        KbPageResponse response = saveAndRespond(page);
        log.info("KBページを更新しました: id={}", pageId);
        return response;
    }

    /**
     * ページを論理削除する。子孫も一括削除し、ピン留めを物理削除する。
     */
    @Transactional
    public void deletePage(Long pageId, String scopeType, Long scopeId) {
        KbPageEntity page = findPageByIdAndScope(pageId, scopeType, scopeId);

        // 子孫IDを取得（自身のpathをプレフィックスとして使用）
        List<Long> descendantIds = pageQueryRepository.findIdsByPathPrefixAndScope(
                page.getPath() + "/", scopeType, scopeId);

        // 自身を論理削除
        page.softDelete();
        pageRepository.save(page);

        // 子孫を論理削除
        if (!descendantIds.isEmpty()) {
            List<KbPageEntity> descendants = pageRepository.findAllById(descendantIds);
            descendants.forEach(KbPageEntity::softDelete);
            pageRepository.saveAll(descendants);
        }

        // 対象 + 子孫のピン留めを物理削除
        Set<Long> deletedIds = new HashSet<>(descendantIds);
        deletedIds.add(pageId);
        pagePinRepository.deleteAll(
                pagePinRepository.findByScopeTypeAndScopeIdOrderBySortOrderAsc(scopeType, scopeId).stream()
                        .filter(pin -> deletedIds.contains(pin.getKbPageId()))
                        .toList());

        log.info("KBページを論理削除しました: id={}, 子孫件数={}", pageId, descendantIds.size());
    }

    /**
     * ページを移動する。循環参照・深さ上限を確認し、path/depthを一括更新する。
     */
    @Transactional
    public void movePage(Long pageId, Long newParentId, String scopeType, Long scopeId) {
        KbPageEntity page = findPageByIdAndScope(pageId, scopeType, scopeId);

        KbPageEntity newParent = null;
        if (newParentId != null) {
            // BOLA是正: 移動先親IDは同一scope内でのみ解決する（他team/orgの配下への越境移動を防ぐ）
            newParent = findPageByIdAndScope(newParentId, scopeType, scopeId);

            // 循環参照チェック: 新親のpathが自身のpathで始まっていないか確認
            if (newParent.getPath().startsWith(page.getPath() + "/")
                    || newParent.getPath().equals(page.getPath())) {
                throw new BusinessException(KnowledgeBaseErrorCode.KB_005);
            }
        }

        // サブツリーの最大深さを計算
        List<Long> subtreeIds = pageQueryRepository.findIdsByPathPrefixAndScope(
                page.getPath() + "/", scopeType, scopeId);
        int subtreeMaxDepth = page.getDepth(); // 自身の深さを起点
        if (!subtreeIds.isEmpty()) {
            List<KbPageEntity> subtreePages = pageRepository.findAllById(subtreeIds);
            subtreeMaxDepth = subtreePages.stream()
                    .mapToInt(KbPageEntity::getDepth)
                    .max()
                    .orElse(page.getDepth());
        }

        int newParentDepth = newParent != null ? newParent.getDepth() : -1;
        int newPageDepth = newParentDepth + 1;
        int depthDiff = subtreeMaxDepth - page.getDepth();
        int maxNewDepth = newPageDepth + depthDiff;

        if (maxNewDepth > MAX_DEPTH) {
            throw new BusinessException(KnowledgeBaseErrorCode.KB_004);
        }

        // 新しいpath prefix設定
        String oldPathPrefix = page.getPath();
        String newPath = newParent != null ? newParent.getPath() + "/" + pageId : "/" + pageId;
        int newDepth = newPageDepth;
        // applyMove 前に旧深さを保存（子孫の相対深さ計算に使用する）
        int oldDepth = page.getDepth();

        // 自身のpath/depth更新（managed entity を直接ミューテートして UPDATE する）
        page.applyMove(newParent, newPath, newDepth);
        pageRepository.save(page);

        // 子孫のpath/depth再計算と一括UPDATE
        if (!subtreeIds.isEmpty()) {
            List<KbPageEntity> descendants = pageRepository.findAllById(subtreeIds);
            descendants.forEach(d -> {
                String newChildPath = newPath + d.getPath().substring(oldPathPrefix.length());
                int newChildDepth = newDepth + (d.getDepth() - oldDepth);
                d.applyMove(d.getParent(), newChildPath, newChildDepth);
            });
            pageRepository.saveAll(descendants);
        }

        log.info("KBページを移動しました: id={}, newParentId={}", pageId, newParentId);
    }

    /**
     * ページを公開する。DRAFT or ARCHIVEDからPUBLISHEDに変更する。
     */
    @Transactional
    public KbPageResponse publishPage(Long pageId, String scopeType, Long scopeId) {
        KbPageEntity page = findPageByIdAndScope(pageId, scopeType, scopeId);

        if (page.getStatus() == PageStatus.PUBLISHED) {
            return mapper.toResponse(page);
        }

        page.applyStatus(PageStatus.PUBLISHED);
        KbPageResponse response = saveAndRespond(page);

        log.info("KBページを公開しました: id={}", pageId);
        return response;
    }

    /**
     * ページをアーカイブする。PUBLISHEDからARCHIVEDに変更する。
     */
    @Transactional
    public KbPageResponse archivePage(Long pageId, String scopeType, Long scopeId) {
        KbPageEntity page = findPageByIdAndScope(pageId, scopeType, scopeId);

        if (page.getStatus() != PageStatus.PUBLISHED) {
            return mapper.toResponse(page);
        }

        page.applyStatus(PageStatus.ARCHIVED);
        KbPageResponse response = saveAndRespond(page);

        log.info("KBページをアーカイブしました: id={}", pageId);
        return response;
    }

    // ========================================
    // ピン留め
    // ========================================

    /**
     * スコープのピン留めページ一覧を、留めた順に取得する（閲覧できるページだけ）。
     */
    public List<KbPageSummaryResponse> getPinnedPages(String scopeType, Long scopeId, boolean admin) {
        List<Long> pageIds = pagePinRepository
                .findByScopeTypeAndScopeIdOrderBySortOrderAsc(scopeType, scopeId).stream()
                .map(KbPagePinEntity::getKbPageId)
                .toList();
        return pageRepository.findAllInOrder(pageIds).stream()
                .filter(p -> KbAccessGuard.isVisible(p, admin))
                .map(mapper::toSummaryResponse)
                .toList();
    }

    /**
     * ページをピン留めする。上限（10）を確認する。
     */
    @Transactional
    public void pinPage(Long pageId, String scopeType, Long scopeId, Long userId) {
        findPageByIdAndScope(pageId, scopeType, scopeId);

        // 重複確認（冪等）
        if (pagePinRepository.findByKbPageIdAndScopeTypeAndScopeId(pageId, scopeType, scopeId).isPresent()) {
            return;
        }

        // 上限確認
        int currentCount = pagePinRepository.findByScopeTypeAndScopeIdOrderBySortOrderAsc(scopeType, scopeId).size();
        if (currentCount >= 10) {
            throw new BusinessException(KnowledgeBaseErrorCode.KB_009);
        }

        KbPagePinEntity pin = KbPagePinEntity.builder()
                .kbPageId(pageId)
                .scopeType(scopeType)
                .scopeId(scopeId)
                .sortOrder(currentCount)
                .pinnedBy(userId)
                .build();
        pagePinRepository.save(pin);

        log.info("ページをピン留めしました: pageId={}, scope={}/{}", pageId, scopeType, scopeId);
    }

    /**
     * ページのピン留めを解除する（物理削除）。
     */
    @Transactional
    public void unpinPage(Long pageId, String scopeType, Long scopeId) {
        findPageByIdAndScope(pageId, scopeType, scopeId);

        pagePinRepository.findByKbPageIdAndScopeTypeAndScopeId(pageId, scopeType, scopeId)
                .ifPresent(pin -> {
                    pagePinRepository.delete(pin);
                    log.info("ページのピン留めを解除しました: pageId={}, scope={}/{}", pageId, scopeType, scopeId);
                });
    }

    /**
     * スコープの最近更新されたページ一覧を取得する（最大20件）。
     */
    public List<KbPageSummaryResponse> getRecentPages(String scopeType, Long scopeId, boolean admin) {
        return pageRepository
                .findByScopeTypeAndScopeIdAndDeletedAtIsNullOrderByPathAsc(scopeType, scopeId)
                .stream()
                .filter(p -> KbAccessGuard.isVisible(p, admin))
                .sorted((a, b) -> {
                    if (a.getUpdatedAt() == null && b.getUpdatedAt() == null) return 0;
                    if (a.getUpdatedAt() == null) return 1;
                    if (b.getUpdatedAt() == null) return -1;
                    return b.getUpdatedAt().compareTo(a.getUpdatedAt());
                })
                .limit(20)
                .map(mapper::toSummaryResponse)
                .toList();
    }

    // ========================================
    // ヘルパー
    // ========================================

    /**
     * IDとスコープでページを取得する。見つからない場合は例外をスローする。
     */
    KbPageEntity findPageByIdAndScope(Long pageId, String scopeType, Long scopeId) {
        KbPageEntity page = pageRepository.findByIdAndDeletedAtIsNull(pageId)
                .orElseThrow(() -> new BusinessException(KnowledgeBaseErrorCode.KB_001));

        if (!page.getScopeType().equals(scopeType) || !page.getScopeId().equals(scopeId)) {
            throw new BusinessException(KnowledgeBaseErrorCode.KB_001);
        }
        return page;
    }

    /** 明示された slug は重複なら KB_003。省略なら題名から採番し、使用済みなら連番を付ける。 */
    private String resolveSlug(CreateKbPageRequest req, String scopeType, Long scopeId) {
        if (req.slug() != null) {
            if (pageQueryRepository.existsBySlugAndScope(req.slug(), scopeType, scopeId, null)) {
                throw new BusinessException(KnowledgeBaseErrorCode.KB_003);
            }
            return req.slug();
        }
        String base = KbSlugGenerator.baseOf(req.title());
        return KbSlugGenerator.unique(base, pageQueryRepository.findUsedSlugs(base, scopeType, scopeId));
    }

    /** 保存して応答にする。version と updatedAt は反映時に決まるので、応答を作る前に反映する。 */
    private KbPageResponse saveAndRespond(KbPageEntity page) {
        KbPageEntity saved = pageRepository.save(page);
        pageRepository.flush();
        return mapper.toResponse(saved);
    }

    /**
     * 現在ページの内容をリビジョンとして保存する。版数が30超過した場合は最古版を削除する。
     */
    private void saveRevision(KbPageEntity page, Long editorId) {
        int maxRevisionNumber = revisionRepository.countByKbPageId(page.getId());

        KbPageRevisionEntity revision = KbPageRevisionEntity.builder()
                .kbPageId(page.getId())
                .revisionNumber(maxRevisionNumber + 1)
                .title(page.getTitle())
                .body(page.getBody())
                .editorId(editorId)
                .build();
        revisionRepository.save(revision);

        // 版数 > 30 の場合、最古版を削除
        if (maxRevisionNumber + 1 > MAX_REVISIONS) {
            revisionRepository.findFirstByKbPageIdOrderByRevisionNumberAsc(page.getId())
                    .ifPresent(revisionRepository::delete);
        }
    }
}
