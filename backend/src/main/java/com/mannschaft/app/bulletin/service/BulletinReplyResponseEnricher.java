package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.dto.ReplyAuthorResponse;
import com.mannschaft.app.bulletin.dto.ReplyResponse;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.membership.authorship.AuthorView;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 認可済み返信の投稿者表示情報と閲覧者別の可否を、業務トランザクションの外で補完する。
 * Controllerが既存Serviceの正常応答に対して呼び、親子をまとめて一括解決する。
 * 他ドメインの名前解決を業務TXへ取り込まないため、Transactionalを付けない。
 *
 * <p>チーム・組織の掲示板では、在籍しない投稿者の返信を名無し（authorId も null）にする
 * （名無しさん第1弾 CMP-261222-2300）。判定スコープは返信先スレッドのエンティティから取る。</p>
 */
@Service
@RequiredArgsConstructor
public class BulletinReplyResponseEnricher {
    /** 村・大会・個人の掲示板で投稿者 ID が無いときの代替表示（第1弾の対象外ゆえ従来どおり）。 */
    private static final ReplyAuthorResponse UNKNOWN_AUTHOR = new ReplyAuthorResponse(null, "不明なユーザー", null);

    private final BulletinThreadRepository threadRepository;
    private final BulletinAuthorViews authorViews;
    private final BulletinAccessGuard accessGuard;

    public Page<ReplyResponse> enrich(Page<ReplyResponse> replies, Long viewerId) {
        if (replies.isEmpty()) return replies;
        Context context = resolve(replies.getContent(), viewerId);
        return replies.map(reply -> enrich(reply, context));
    }

    public ReplyResponse enrich(ReplyResponse reply, Long viewerId) {
        return enrich(reply, resolve(List.of(reply), viewerId));
    }

    private record Context(Long viewerId, Map<Long, BulletinThreadEntity> threads,
                           BulletinAuthorViews.Authors authors, Map<Long, Boolean> manageContent) {
    }

    /** 同梱される子返信まで集め、スレッド・投稿者・管理の資格をそれぞれまとめて取得する。 */
    private Context resolve(List<ReplyResponse> replies, Long viewerId) {
        List<ReplyResponse> all = new ArrayList<>();
        flatten(replies, all);
        Map<Long, BulletinThreadEntity> threads = threadRepository
                .findAllById(all.stream().map(ReplyResponse::getThreadId).distinct().toList())
                .stream()
                .collect(Collectors.toMap(BulletinThreadEntity::getId, thread -> thread));
        BulletinAuthorViews.Authors authors = authorViews.resolve(all.stream()
                .filter(reply -> threads.containsKey(reply.getThreadId()))
                .map(reply -> {
                    BulletinThreadEntity thread = threads.get(reply.getThreadId());
                    return new BulletinAuthorViews.Row(thread.getScopeType(), thread.getScopeId(), reply.getAuthorId());
                })
                .toList());
        return new Context(viewerId, threads, authors, new HashMap<>());
    }

    private void flatten(List<ReplyResponse> replies, List<ReplyResponse> all) {
        for (ReplyResponse reply : replies) {
            all.add(reply);
            if (reply.getChildren() != null) flatten(reply.getChildren(), all);
        }
    }

    private ReplyResponse enrich(ReplyResponse reply, Context context) {
        List<ReplyResponse> children = reply.getChildren() == null ? List.of()
                : reply.getChildren().stream().map(child -> enrich(child, context)).toList();
        BulletinThreadEntity thread = context.threads().get(reply.getThreadId());
        ScopeType scopeType = thread == null ? null : thread.getScopeType();
        Long authorId = reply.getAuthorId();
        boolean isMine = context.viewerId() != null && context.viewerId().equals(authorId);

        ReplyAuthorResponse author;
        Long visibleAuthorId = authorId;
        if (thread == null) {
            // スコープが分からない返信は本名へ倒さず名無しにする
            author = new ReplyAuthorResponse(null, null, null, true);
            visibleAuthorId = null;
        } else if (authorId == null) {
            author = BulletinAuthorViews.isNanashiScope(scopeType)
                    ? new ReplyAuthorResponse(null, null, null) : UNKNOWN_AUTHOR;
        } else {
            AuthorView view = context.authors().get(scopeType, thread.getScopeId(), authorId);
            author = new ReplyAuthorResponse(view.userId(), view.displayName(), view.avatarUrl(), view.anonymous());
            visibleAuthorId = view.userId();
        }

        boolean canEdit = thread != null && isMine && !Boolean.TRUE.equals(thread.getIsLocked());
        boolean canDelete = thread != null && (isMine || (context.viewerId() != null
                && BulletinAuthorViews.isNanashiScope(scopeType)
                && context.manageContent().computeIfAbsent(thread.getId(), id ->
                        accessGuard.canManageContent(context.viewerId(), scopeType, thread.getScopeId()))));

        return reply.toBuilder()
                .authorId(visibleAuthorId)
                .author(author)
                .isMine(isMine)
                .canEdit(canEdit)
                .canDelete(canDelete)
                .children(children)
                .build();
    }
}
