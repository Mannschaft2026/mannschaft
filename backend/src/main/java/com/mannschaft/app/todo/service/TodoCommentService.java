package com.mannschaft.app.todo.service;

import com.mannschaft.app.todo.security.AuthorizedTodo;
import com.mannschaft.app.todo.policy.TodoAction;
import com.mannschaft.app.todo.security.TodoEntry;
import com.mannschaft.app.todo.security.TodoAccessGuard;
import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.todo.TodoErrorCode;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.dto.CommentResponse;
import com.mannschaft.app.todo.dto.CreateCommentRequest;
import com.mannschaft.app.todo.dto.ProjectResponse;
import com.mannschaft.app.todo.dto.UpdateCommentRequest;
import com.mannschaft.app.todo.entity.TodoCommentEntity;
import com.mannschaft.app.todo.repository.TodoCommentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * TODOコメントサービス。コメントのCRUDを担当する。可否は窓口 {@link TodoAccessGuard} に任せる。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class TodoCommentService {

    private final TodoCommentRepository commentRepository;
    private final TodoAccessGuard todoAccessGuard;
    private final NameResolverService nameResolverService;

    /**
     * コメント一覧を取得する。
     *
     * <p>TODO を見られる人だけ（{@link TodoAction#VIEW}）。</p>
     *
     * @param todoId    Todo ID
     * @param scopeType path のスコープ種別（TEAM / ORGANIZATION）
     * @param scopeId   path のスコープ ID（内部 teamId / organizationId）
     * @param userId    操作ユーザー ID
     * @param page      ページ番号（0始まり）
     * @param size      ページサイズ
     * @return コメント一覧
     */
    public PagedResponse<CommentResponse> listComments(Long todoId, TodoScopeType scopeType, Long scopeId,
                                                       Long userId, int page, int size) {
        todoAccessGuard.authorize(TodoAction.VIEW, todoId, TodoEntry.of(scopeType, scopeId), userId);
        Page<TodoCommentEntity> pageResult = commentRepository
                .findByTodoIdOrderByCreatedAtAsc(todoId, PageRequests.of(page, size));

        List<CommentResponse> responses = pageResult.getContent().stream()
                .map(this::toCommentResponse)
                .toList();

        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                pageResult.getTotalElements(), pageResult.getNumber(), pageResult.getSize(), pageResult.getTotalPages());
        return PagedResponse.of(responses, meta);
    }

    /**
     * コメントを追加する。
     *
     * <p>TODO を進められる人だけ（{@link TodoAction#PROGRESS}）。</p>
     *
     * @param todoId    Todo ID
     * @param scopeType path のスコープ種別（TEAM / ORGANIZATION）
     * @param scopeId   path のスコープ ID（内部 teamId / organizationId）
     * @param request   作成リクエスト
     * @param userId    投稿者ID
     * @return 作成されたコメント
     */
    @Transactional
    public ApiResponse<CommentResponse> addComment(Long todoId, TodoScopeType scopeType, Long scopeId,
                                                   CreateCommentRequest request, Long userId) {
        todoAccessGuard.authorize(TodoAction.PROGRESS, todoId, TodoEntry.of(scopeType, scopeId), userId);

        TodoCommentEntity comment = TodoCommentEntity.builder()
                .todoId(todoId)
                .userId(userId)
                .body(request.getBody())
                .build();

        comment = commentRepository.save(comment);
        log.info("コメント追加: id={}, todoId={}, userId={}", comment.getId(), todoId, userId);
        return ApiResponse.of(toCommentResponse(comment));
    }

    /**
     * コメントを更新する。本人のみ編集可能。
     *
     * <p>TODO を進められる人だけ（{@link TodoAction#PROGRESS}）。そのうえで本人のコメントかを照合する。</p>
     *
     * @param todoId    Todo ID
     * @param scopeType path のスコープ種別（TEAM / ORGANIZATION）
     * @param scopeId   path のスコープ ID（内部 teamId / organizationId）
     * @param commentId コメントID
     * @param request   更新リクエスト
     * @param userId    操作ユーザーID
     * @return 更新されたコメント
     */
    @Transactional
    public ApiResponse<CommentResponse> updateComment(Long todoId, TodoScopeType scopeType, Long scopeId,
                                                       Long commentId, UpdateCommentRequest request, Long userId) {
        todoAccessGuard.authorize(TodoAction.PROGRESS, todoId, TodoEntry.of(scopeType, scopeId), userId);

        TodoCommentEntity comment = commentRepository.findByIdAndTodoId(commentId, todoId)
                .orElseThrow(() -> new BusinessException(TodoErrorCode.COMMENT_NOT_FOUND));

        if (!comment.getUserId().equals(userId)) {
            throw new BusinessException(TodoErrorCode.COMMENT_NOT_OWNER);
        }

        comment.updateBody(request.getBody());
        comment = commentRepository.save(comment);
        return ApiResponse.of(toCommentResponse(comment));
    }

    /**
     * コメントを削除する。本人またはADMINが削除可能。
     *
     * @param todoId    Todo ID
     * @param commentId コメントID
     * @param userId    操作ユーザーID
     */
    @Transactional
    public void deleteComment(Long todoId, TodoScopeType scopeType, Long scopeId, Long commentId, Long userId) {
        AuthorizedTodo todo = todoAccessGuard.authorize(
                TodoAction.PROGRESS, todoId, TodoEntry.of(scopeType, scopeId), userId);

        TodoCommentEntity comment = commentRepository.findByIdAndTodoId(commentId, todoId)
                .orElseThrow(() -> new BusinessException(TodoErrorCode.COMMENT_NOT_FOUND));

        // 本人またはADMIN/DEPUTY_ADMINが削除可能
        if (!comment.getUserId().equals(userId) && !todoAccessGuard.isManager(todo, userId)) {
            throw new BusinessException(TodoErrorCode.COMMENT_NOT_OWNER);
        }

        commentRepository.delete(comment);
        log.info("コメント削除: id={}, todoId={}", commentId, todoId);
    }

    // --- プライベートメソッド ---

    /**
     * エンティティをレスポンスDTOに変換する。
     */
    private CommentResponse toCommentResponse(TodoCommentEntity entity) {
        Map<Long, String> nameMap = nameResolverService.resolveUserDisplayNames(Set.of(entity.getUserId()));
        return new CommentResponse(
                entity.getId(), entity.getTodoId(),
                new ProjectResponse.UserInfo(entity.getUserId(), nameMap.getOrDefault(entity.getUserId(), "")),
                entity.getBody(), entity.getCreatedAt(), entity.getUpdatedAt());
    }
}
