package com.mannschaft.app.circulation.service;

import com.mannschaft.app.circulation.CirculationErrorCode;
import com.mannschaft.app.circulation.CirculationMapper;
import com.mannschaft.app.circulation.CirculationStatus;
import com.mannschaft.app.circulation.dto.CommentResponse;
import com.mannschaft.app.circulation.dto.CreateCommentRequest;
import com.mannschaft.app.circulation.dto.UpdateCommentRequest;
import com.mannschaft.app.circulation.entity.CirculationCommentEntity;
import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.circulation.repository.CirculationCommentRepository;
import com.mannschaft.app.circulation.repository.CirculationDocumentRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 回覧コメントサービス。回覧文書に対するコメントのCRUDを担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CirculationCommentService {

    private final CirculationDocumentRepository documentRepository;
    private final CirculationCommentRepository commentRepository;
    private final CirculationMapper circulationMapper;

    /**
     * コメント一覧・作成の読取 ACL ガード用。
     * Bean 不在のテスト構成では {@code null} 注入され、ガードはスキップされる
     * （{@link com.mannschaft.app.circulation.service.CirculationService} と同一パターン）。
     */
    private final ContentVisibilityChecker contentVisibilityChecker;

    /**
     * 下書き（DRAFT）の可視性判定（作成者・管理権限者以外には不在扱い）に使う（CMP-261126-2258）。
     * Bean 不在のテスト構成では {@code null} 注入され、管理権限なしとして扱う。
     */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * コメントの更新・削除の本人性判定に用いるガード。
     *
     * <p>対象コメントが<b>パスで指定された文書に属し、かつ操作者が投稿者本人</b>であることを
     * {@link CirculationAccessGuard#requireCommentAuthor} で検証してから実行する。</p>
     */
    private final CirculationAccessGuard circulationAccessGuard;

    /**
     * コメント一覧をページング取得する。
     *
     * <p>文書の詳細・一覧と同じ閲覧定義 {@link CirculationReadAccess#canRead} で保護する（CMP-261206-0222）。
     * 文書不在と、読めない相手には同一の {@code VISIBILITY_004}（404）を返す。</p>
     *
     * @param documentId 文書ID
     * @param pageable   ページング情報
     * @return コメントレスポンスのページ
     */
    public Page<CommentResponse> listComments(Long documentId, Pageable pageable) {
        if (contentVisibilityChecker != null) {
            Long viewerId = SecurityUtils.getCurrentUserIdOrNull();
            // CMP-261126-2258 / CMP-261206-0222: 文書不在と、読めない相手（他人の下書き・非あて先の一般メンバー・他テナント）を
            // この EP の不在応答（VISIBILITY_004 / 404）と同一にする。
            CirculationDocumentEntity document = documentRepository.findById(documentId).orElse(null);
            if (!CirculationReadAccess.canRead(document, viewerId, scopeContentAccessGate, contentVisibilityChecker)) {
                throw new BusinessException(
                        com.mannschaft.app.common.visibility.VisibilityErrorCode.VISIBILITY_004);
            }
        }
        Page<CirculationCommentEntity> page =
                commentRepository.findByDocumentIdOrderByCreatedAtAsc(documentId, pageable);
        return page.map(circulationMapper::toCommentResponse);
    }

    /**
     * コメントを作成する。
     *
     * @param documentId 文書ID
     * @param userId     ユーザーID
     * @param request    作成リクエスト
     * @return 作成されたコメントレスポンス
     */
    @Transactional
    public CommentResponse createComment(Long documentId, Long userId, CreateCommentRequest request) {
        CirculationDocumentEntity document = documentRepository.findById(documentId)
                .orElseThrow(() -> new BusinessException(CirculationErrorCode.DOCUMENT_NOT_FOUND));
        // コメント投稿は読める文書に限る（listComments・詳細・一覧と同じ定義 CirculationReadAccess。CMP-261206-0222）。
        // 読めない相手（他人の下書き・非あて先の一般メンバー・他テナント）には不在と同一の DOCUMENT_NOT_FOUND を返す。
        if (contentVisibilityChecker != null
                && !CirculationReadAccess.canRead(document, userId, scopeContentAccessGate, contentVisibilityChecker)) {
            throw new BusinessException(CirculationErrorCode.DOCUMENT_NOT_FOUND);
        }
        // F05.2: コメント投稿は DRAFT / IN_PROGRESS（ACTIVE）のみ。COMPLETED / CANCELLED は証跡の完結性のため 409。
        // 読めない相手には上の不在応答を先に返し、状態の差で存在を漏らさない（CMP-261206-0222）。
        if (document.getStatus() != CirculationStatus.DRAFT && document.getStatus() != CirculationStatus.ACTIVE) {
            throw new BusinessException(CirculationErrorCode.INVALID_DOCUMENT_STATUS);
        }

        CirculationCommentEntity comment = CirculationCommentEntity.builder()
                .documentId(documentId)
                .userId(userId)
                .body(request.getBody())
                .build();

        CirculationCommentEntity saved = commentRepository.save(comment);
        document.incrementCommentCount();
        documentRepository.save(document);

        log.info("コメント作成: documentId={}, commentId={}", documentId, saved.getId());
        return circulationMapper.toCommentResponse(saved);
    }

    /**
     * コメントを更新する。
     *
     * @param documentId 文書ID
     * @param commentId  コメントID
     * @param userId     ユーザーID
     * @param request    更新リクエスト
     * @return 更新されたコメントレスポンス
     */
    @Transactional
    public CommentResponse updateComment(Long documentId, Long commentId, Long userId,
                                         UpdateCommentRequest request) {
        CirculationCommentEntity comment = findCommentOrThrow(documentId, commentId);
        circulationAccessGuard.requireCommentAuthor(comment, documentId, userId);

        comment.updateBody(request.getBody());
        CirculationCommentEntity saved = commentRepository.save(comment);

        log.info("コメント更新: documentId={}, commentId={}", documentId, commentId);
        return circulationMapper.toCommentResponse(saved);
    }

    /**
     * コメントを論理削除する。
     *
     * @param documentId 文書ID
     * @param commentId  コメントID
     * @param userId     ユーザーID
     */
    @Transactional
    public void deleteComment(Long documentId, Long commentId, Long userId) {
        CirculationCommentEntity comment = findCommentOrThrow(documentId, commentId);
        circulationAccessGuard.requireCommentAuthor(comment, documentId, userId);

        comment.softDelete();
        commentRepository.save(comment);

        CirculationDocumentEntity document = documentRepository.findById(documentId)
                .orElseThrow(() -> new BusinessException(CirculationErrorCode.DOCUMENT_NOT_FOUND));
        document.decrementCommentCount();
        documentRepository.save(document);

        log.info("コメント削除: documentId={}, commentId={}", documentId, commentId);
    }

    /**
     * コメントを取得する。存在しない場合は例外をスローする。
     */
    private CirculationCommentEntity findCommentOrThrow(Long documentId, Long commentId) {
        return commentRepository.findByIdAndDocumentId(commentId, documentId)
                .orElseThrow(() -> new BusinessException(CirculationErrorCode.COMMENT_NOT_FOUND));
    }
}
