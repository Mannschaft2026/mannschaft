package com.mannschaft.app.knowledgebase.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.knowledgebase.KnowledgeBaseErrorCode;
import com.mannschaft.app.knowledgebase.dto.CreateKbPageRequest;
import com.mannschaft.app.knowledgebase.dto.KbPageResponse;
import com.mannschaft.app.knowledgebase.dto.KbPageRevisionResponse;
import com.mannschaft.app.knowledgebase.dto.KbPageRevisionSummaryResponse;
import com.mannschaft.app.knowledgebase.dto.KbPageSummaryResponse;
import com.mannschaft.app.knowledgebase.dto.UpdateKbPageRequest;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * チームと組織の Controller が共有する入口。認可（{@link KbAccessGuard}）をしてから各 Service を呼ぶ。
 * 仕様は両スコープで同一なので、違い（{@code scopeType}）は引数だけに閉じ込める。
 */
@Component
@RequiredArgsConstructor
public class KbScopeFacade {

    private final KbAccessGuard accessGuard;
    private final KbPageService pageService;
    private final KbRevisionService revisionService;
    private final KbSearchService searchService;
    private final KbFavoriteService favoriteService;
    private final ScopeLifecycleLockService lifecycleLockService;
    private final TeamWaiverScopeLifecycleQuery teams;
    private final OrganizationWaiverScopeLifecycleQuery organizations;
    private final KbWriteTransaction writeTransaction;

    // ───────── 参照 ─────────

    public List<KbPageSummaryResponse> getPageTree(String scopeType, Long scopeId) {
        boolean admin = requireReader(scopeType, scopeId);
        return pageService.getPageTree(scopeType, scopeId, admin);
    }

    public KbPageResponse getPage(String scopeType, Long scopeId, Long pageId) {
        boolean admin = requireReader(scopeType, scopeId);
        return pageService.getPage(pageId, scopeType, scopeId, currentUserId(), admin);
    }

    public List<KbPageSummaryResponse> getRecentPages(String scopeType, Long scopeId) {
        boolean admin = requireReader(scopeType, scopeId);
        return pageService.getRecentPages(scopeType, scopeId, admin);
    }

    public List<KbPageSummaryResponse> getPinnedPages(String scopeType, Long scopeId) {
        boolean admin = requireReader(scopeType, scopeId);
        return pageService.getPinnedPages(scopeType, scopeId, admin);
    }

    public List<KbPageSummaryResponse> search(String scopeType, Long scopeId, String keyword) {
        boolean admin = requireReader(scopeType, scopeId);
        return searchService.search(keyword, scopeType, scopeId, admin);
    }

    public List<KbPageSummaryResponse> getFavorites(String scopeType, Long scopeId) {
        boolean admin = requireReader(scopeType, scopeId);
        return favoriteService.getFavorites(currentUserId(), scopeType, scopeId, admin);
    }

    public List<KbPageRevisionSummaryResponse> getRevisions(String scopeType, Long scopeId, Long pageId) {
        boolean admin = requireReader(scopeType, scopeId);
        return revisionService.getRevisions(pageId, scopeType, scopeId, currentUserId(), admin);
    }

    public KbPageRevisionResponse getRevision(String scopeType, Long scopeId, Long pageId, Long revisionId) {
        boolean admin = requireReader(scopeType, scopeId);
        return revisionService.getRevision(pageId, revisionId, scopeType, scopeId, currentUserId(), admin);
    }

    // ───────── 管理者だけの操作 ─────────

    public KbPageResponse createPage(String scopeType, Long scopeId, CreateKbPageRequest request) {
        var scope = authorizeAdminWrite(scopeType, scopeId);
        var command = new KbPageService.CreateKbPageRequest(
                request.title(), request.slug(), request.body(), request.icon(), request.accessLevel(),
                request.parentId(), request.templateId());
        return writeTransaction.execute(scope, () -> pageService.createPage(scopeType, scopeId, currentUserId(), command));
    }

    public KbPageResponse updatePage(String scopeType, Long scopeId, Long pageId, UpdateKbPageRequest request) {
        var scope = authorizeAdminWrite(scopeType, scopeId);
        var command = new KbPageService.UpdateKbPageRequest(
                request.title(), request.body(), request.icon(), request.accessLevel(), request.version());
        return writeTransaction.execute(scope, () -> pageService.updatePage(pageId, scopeType, scopeId, currentUserId(), command));
    }

    public void deletePage(String scopeType, Long scopeId, Long pageId) {
        var scope = authorizeAdminWrite(scopeType, scopeId);
        runWrite(scope, () -> pageService.deletePage(pageId, scopeType, scopeId));
    }

    public void movePage(String scopeType, Long scopeId, Long pageId, Long newParentId) {
        var scope = authorizeAdminWrite(scopeType, scopeId);
        runWrite(scope, () -> pageService.movePage(pageId, newParentId, scopeType, scopeId));
    }

    public KbPageResponse publishPage(String scopeType, Long scopeId, Long pageId) {
        var scope = authorizeAdminWrite(scopeType, scopeId);
        return writeTransaction.execute(scope, () -> pageService.publishPage(pageId, scopeType, scopeId));
    }

    public KbPageResponse archivePage(String scopeType, Long scopeId, Long pageId) {
        var scope = authorizeAdminWrite(scopeType, scopeId);
        return writeTransaction.execute(scope, () -> pageService.archivePage(pageId, scopeType, scopeId));
    }

    public void pinPage(String scopeType, Long scopeId, Long pageId) {
        var scope = authorizeAdminWrite(scopeType, scopeId);
        runWrite(scope, () -> pageService.pinPage(pageId, scopeType, scopeId, currentUserId()));
    }

    public void unpinPage(String scopeType, Long scopeId, Long pageId) {
        var scope = authorizeAdminWrite(scopeType, scopeId);
        runWrite(scope, () -> pageService.unpinPage(pageId, scopeType, scopeId));
    }

    public KbPageResponse restoreRevision(String scopeType, Long scopeId, Long pageId, Long revisionId) {
        var scope = authorizeAdminWrite(scopeType, scopeId);
        return writeTransaction.execute(scope,
                () -> revisionService.restoreRevision(pageId, revisionId, scopeType, scopeId, currentUserId(), true));
    }

    // ───────── 本人のブックマーク ─────────

    public void addFavorite(String scopeType, Long scopeId, Long pageId) {
        var scope = capture(scopeType, scopeId);
        boolean admin = requireReader(scopeType, scopeId);
        requireLiveParent(scope);
        runWrite(scope, () -> favoriteService.addFavorite(pageId, scopeType, scopeId, currentUserId(), admin));
    }

    public void removeFavorite(String scopeType, Long scopeId, Long pageId) {
        var scope = capture(scopeType, scopeId);
        accessGuard.requireMember(currentUserId(), scopeId, scopeType);
        requireLiveParent(scope);
        runWrite(scope, () -> favoriteService.removeFavorite(pageId, scopeType, scopeId, currentUserId()));
    }

    private boolean requireReader(String scopeType, Long scopeId) {
        return accessGuard.requireReader(currentUserId(), scopeId, scopeType);
    }

    private ExpectedGeneration authorizeAdminWrite(String scopeType, Long scopeId) {
        var scope = capture(scopeType, scopeId);
        accessGuard.requireAdmin(currentUserId(), scopeId, scopeType);
        requireLiveParent(scope);
        return scope;
    }

    private ExpectedGeneration capture(String scopeType, Long scopeId) {
        ScopeLifecycleKind kind = ScopeLifecycleKind.valueOf(scopeType);
        return new ExpectedGeneration(kind, scopeId, lifecycleLockService.readGeneration(kind, scopeId),
                KnowledgeBaseErrorCode.KB_001);
    }

    private void requireLiveParent(ExpectedGeneration scope) {
        var parent = switch (scope.kind()) {
            case TEAM -> teams.readCommittedState(scope.id());
            case ORGANIZATION -> organizations.readCommittedState(scope.id());
        };
        if (parent.isEmpty() || parent.get().deleted()) {
            throw new BusinessException(scope.rejectionCode());
        }
    }

    private void runWrite(ExpectedGeneration scope, Runnable write) {
        writeTransaction.execute(scope, () -> {
            write.run();
            return null;
        });
    }

    private static Long currentUserId() {
        return SecurityUtils.getCurrentUserId();
    }
}
