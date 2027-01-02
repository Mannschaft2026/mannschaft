package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.dto.BlogPostResponse;
import com.mannschaft.app.cms.dto.CreateBlogPostRequest;
import com.mannschaft.app.cms.dto.UpdateBlogPostRequest;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 各書き込みで、記事・slug・添付より先に親の共通行を確保する。 */
@Component
@RequiredArgsConstructor
class BlogPostDirectWriteTransaction {

    private final ScopeLifecycleLockService locks;
    private final BlogPostService posts;

    @Transactional
    @RetryOnAutoSlugConflict
    public BlogPostResponse create(ExpectedGeneration scope, Long userId, CreateBlogPostRequest request,
            BlogPostService.CreateState state) {
        lock(scope);
        return posts.createResolvedPost(userId, request, state);
    }

    @Transactional
    BlogPostResponse update(ExpectedGeneration scope, Long id, Long userId, UpdateBlogPostRequest request) {
        lock(scope);
        return posts.updateScopedPost(id, userId, request, scope.kind(), scope.id());
    }

    @Transactional
    void delete(ExpectedGeneration scope, Long id) {
        lock(scope);
        posts.deleteScopedPost(id, scope.kind(), scope.id());
    }

    private void lock(ExpectedGeneration scope) {
        locks.lockAndCheckGeneration(scope.kind(), scope.id(), scope.generation(), scope.rejectionCode());
    }
}
