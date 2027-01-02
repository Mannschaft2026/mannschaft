package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.dto.BlogPostResponse;
import com.mannschaft.app.cms.dto.CreateBlogPostRequest;
import com.mannschaft.app.cms.dto.UpdateBlogPostRequest;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.publicview.service.PostAuthorSnapshotService;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Optional;

/** 通常の HTTP 記事書き込みで、既存認可を済ませてから親削除と直列化する。 */
@Service
@RequiredArgsConstructor
public class BlogPostDirectWriteFacade {

    private final BlogPostService posts;
    private final BlogPostRepository postRepository;
    private final TeamService teamService;
    private final OrganizationService organizationService;
    private final TeamWaiverScopeLifecycleQuery teams;
    private final OrganizationWaiverScopeLifecycleQuery organizations;
    private final ScopeLifecycleLockService locks;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final AccessControlService accessControlService;
    private final ContentVisibilityChecker visibilityChecker;
    private final PostAuthorSnapshotService authorSnapshots;
    private final BlogPostDirectWriteTransaction transaction;

    public BlogPostResponse createPost(Long userId, CreateBlogPostRequest request) {
        // 既存サービスに個人記事と、単一スコープ制約に適合しない入力の扱いを委ねる。
        if ((request.getTeamId() == null) == (request.getOrganizationId() == null)) {
            return posts.createPost(userId, request);
        }

        var postType = BlogPostService.createPostType(request);
        var priority = BlogPostService.createPriority(request);
        Long teamId = request.getTeamId() != null ? BlogPostScopeSlugResolver.resolveTeamId(request.getTeamId(), teamService) : null;
        Long organizationId = request.getOrganizationId() != null
                ? BlogPostScopeSlugResolver.resolveOrganizationId(request.getOrganizationId(), organizationService) : null;
        var visibility = BlogPostService.createVisibility(request, teamId, organizationId, userId);
        var scope = capture(teamId, organizationId, CommonErrorCode.COMMON_002).orElseThrow();
        if (!scopeContentAccessGate.hasScopeAdminOrDelegatedPermission(
                userId, scope.id(), scope.kind().name(), BlogPostViewAccessGuard.MANAGE_CONTENT)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        requireLiveScope(scope);
        String snapshot = teamId != null ? authorSnapshots.resolveForTeamPost(teamId, userId)
                : authorSnapshots.resolveForOrganizationPost(organizationId, userId);
        var state = new BlogPostService.CreateState(teamId, organizationId, postType, priority, visibility, snapshot);
        return transaction.create(scope, userId, request, state);
    }

    public BlogPostResponse updatePost(Long id, Long userId, UpdateBlogPostRequest request) {
        var scope = authorizeScopedPost(id, userId);
        if (scope.isEmpty()) {
            return posts.updatePost(id, userId, request);
        }
        return transaction.update(scope.get(), id, userId, request);
    }

    public void deletePost(Long id, Long userId) {
        var scope = authorizeScopedPost(id, userId);
        if (scope.isEmpty()) {
            posts.deletePost(id, userId);
            return;
        }
        transaction.delete(scope.get(), id);
    }

    private Optional<ExpectedGeneration> authorizeScopedPost(Long id, Long userId) {
        BlogPostEntity post = postRepository.findById(id)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND));
        var scope = capture(post.getTeamId(), post.getOrganizationId(), CmsErrorCode.POST_NOT_FOUND);
        if (scope.isPresent()) {
            BlogPostViewAccessGuard.assertWritableOrHide(visibilityChecker, accessControlService, post, userId);
            requireLiveScope(scope.get());
        }
        return scope;
    }

    private Optional<ExpectedGeneration> capture(Long teamId, Long organizationId, ErrorCode rejection) {
        if ((teamId == null) == (organizationId == null)) {
            return Optional.empty();
        }
        var kind = teamId != null ? ScopeLifecycleKind.TEAM : ScopeLifecycleKind.ORGANIZATION;
        Long id = teamId != null ? teamId : organizationId;
        return Optional.of(new ExpectedGeneration(kind, id, locks.readGeneration(kind, id), rejection));
    }

    private void requireLiveScope(ExpectedGeneration expected) {
        var parent = switch (expected.kind()) {
            case TEAM -> teams.readCommittedState(expected.id());
            case ORGANIZATION -> organizations.readCommittedState(expected.id());
        };
        if (parent.isEmpty() || parent.get().deleted()) {
            throw new BusinessException(expected.rejectionCode());
        }
    }
}
