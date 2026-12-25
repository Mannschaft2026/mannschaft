package com.mannschaft.app.schedule.service;

import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.membership.authorship.AuthorDirectory;
import com.mannschaft.app.membership.authorship.AuthorScope;
import com.mannschaft.app.membership.authorship.AuthorView;
import com.mannschaft.app.membership.authorship.NameStyle;
import com.mannschaft.app.membership.authorship.ScopedAuthorResolver;
import com.mannschaft.app.schedule.dto.AuthorScoped;
import com.mannschaft.app.schedule.dto.CommentAuthorResponse;
import com.mannschaft.app.schedule.dto.ScheduleCommentResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 予定コメントの投稿者の表示を組み立てる（名無しさん第1弾 CMP-261222-2300）。
 *
 * <p>予定が置かれたチーム・組織に在籍していない投稿者は名無しになる。名無しでも {@code author} は消さず
 * {@code anonymous=true} で返す（userId・名前・アバターは null）。投稿者IDを持たない行と削除済みの行は
 * {@code author} を null のままにする（AC-28）。判定の例外は握りつぶさず上へ投げ、本名へ倒さない（500）。</p>
 *
 * <p>在籍の判定は membership・organization・auth の Repository を読むため、本クラスは
 * {@code @Transactional} を持たず、Controller が {@link ScheduleCommentService} の結果を受け取った後に呼ぶ
 * （番人 D-3T）。解決は一覧・1件ともに1回だけで、件数に比例しない。</p>
 */
@Component
@RequiredArgsConstructor
public class ScheduleCommentAuthorDecorator {

    private final ScopedAuthorResolver authorResolver;

    /** 一覧（同梱の返信を含む）へ投稿者の表示を載せる（順序・件数・ページ情報はそのまま）。 */
    public PagedResponse<ScheduleCommentResponse> decoratePage(
            AuthorScoped<PagedResponse<ScheduleCommentResponse>> source) {
        List<ScheduleCommentResponse> comments = source.body().getData();
        AuthorDirectory authors = resolve(source.scope(), comments);
        return PagedResponse.of(
                comments.stream().map(c -> apply(c, source.scope(), authors)).toList(),
                source.body().getMeta());
    }

    /** 1件の応答へ投稿者の表示を載せる（投稿・編集）。 */
    public ScheduleCommentResponse decorate(AuthorScoped<ScheduleCommentResponse> source) {
        AuthorDirectory authors = resolve(source.scope(), List.of(source.body()));
        return apply(source.body(), source.scope(), authors);
    }

    private AuthorDirectory resolve(AuthorScope scope, List<ScheduleCommentResponse> comments) {
        Set<Long> userIds = new HashSet<>();
        collectUserIds(comments, userIds);
        return authorResolver.resolveInScope(scope, userIds, NameStyle.DISPLAY_NAME);
    }

    private static void collectUserIds(List<ScheduleCommentResponse> comments, Set<Long> userIds) {
        for (ScheduleCommentResponse c : comments) {
            if (c.getAuthorUserId() != null) {
                userIds.add(c.getAuthorUserId());
            }
            if (c.getReplies() != null) {
                collectUserIds(c.getReplies(), userIds);
            }
        }
    }

    private static ScheduleCommentResponse apply(
            ScheduleCommentResponse comment, AuthorScope scope, AuthorDirectory authors) {
        CommentAuthorResponse author = null;
        if (comment.getAuthorUserId() != null) {
            AuthorView view = authors.get(scope, comment.getAuthorUserId());
            author = CommentAuthorResponse.builder()
                    .anonymous(view.anonymous())
                    .userId(view.userId())
                    .displayName(view.displayName())
                    .avatarUrl(view.avatarUrl())
                    .build();
        }
        List<ScheduleCommentResponse> replies = comment.getReplies() == null
                ? null
                : comment.getReplies().stream().map(r -> apply(r, scope, authors)).toList();
        return comment.toBuilder().author(author).replies(replies).build();
    }
}
