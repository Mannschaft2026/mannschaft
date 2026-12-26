package com.mannschaft.app.timeline.service;

import com.mannschaft.app.common.i18n.SharedAuthorWithdrawalLookup;
import com.mannschaft.app.common.i18n.WithdrawnAuthorLabel;
import com.mannschaft.app.timeline.dto.PostDetailResponse;
import com.mannschaft.app.timeline.dto.PostResponse;
import com.mannschaft.app.timeline.dto.TimelineFeedResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** 認可済みの応答に対して取引の外で作者を匿名化する。 */
@Component
@RequiredArgsConstructor
public class TimelineWithdrawnAuthor {
    private final SharedAuthorWithdrawalLookup lookup;
    private final WithdrawnAuthorLabel label;

    public List<PostResponse> posts(List<PostResponse> posts) {
        Set<Long> withdrawn = lookup.findWithdrawn(ids(posts));
        return mask(posts, withdrawn);
    }

    /** ピン変更前に権限と努力由来判定を済ませ、作者を取引の外で照会する。 */
    public java.util.Map<Long, String> precheckPin(ReachableTimelinePost reachable, Long userId,
                                 TimelinePostAccessGuard access, TimelineEffortOperationGuard effort) {
        if (reachable.operation() != TimelinePostAccessGuard.ManagementOperation.PIN) throw new IllegalArgumentException();
        access.checkCanPin(userId, reachable.post());
        effort.rejectIfEffortSource(reachable.postId());
        Long authorId = reachable.post().getUserId();
        Set<Long> withdrawn = lookup.findWithdrawn(authorId == null ? List.of() : List.of(authorId));
        return withdrawn.isEmpty() ? java.util.Map.of() : java.util.Map.of(authorId, label.get());
    }

    public PostResponse maskOne(PostResponse post, java.util.Map<Long, String> withdrawn) {
        var author = post.getAuthor();
        if (author == null || author.userId() == null || !withdrawn.containsKey(author.userId())) return post;
        return post.toBuilder().author(new PostResponse.PostAuthorDto(null, null, author.postedAsType(), safePostedAsId(author.postedAsType(), author.postedAsId())))
                .user(new PostResponse.PostUserDto(null, withdrawn.get(author.userId()), null)).build();
    }

    /** ユーザー別一覧は旧プロフィールと投稿を結び付けない。 */
    public List<PostResponse> postsForUser(Long userId, List<PostResponse> posts) {
        if (posts.isEmpty()) return posts;
        var ids = ids(posts);
        if (userId != null) ids.add(userId);
        Set<Long> withdrawn = lookup.findWithdrawn(ids);
        if (userId != null && withdrawn.contains(userId)) return List.of();
        return mask(posts, withdrawn);
    }

    public TimelineFeedResponse feed(TimelineFeedResponse feed) {
        var all = new ArrayList<>(feed.getData().getPinned());
        all.addAll(feed.getData().getPosts());
        Set<Long> withdrawn = lookup.findWithdrawn(ids(all));
        return new TimelineFeedResponse(new TimelineFeedResponse.FeedData(
                mask(feed.getData().getPinned(), withdrawn), mask(feed.getData().getPosts(), withdrawn)), feed.getMeta());
    }

    public PostDetailResponse detail(PostDetailResponse detail) {
        var ids = ids(detail.getRecentReplies());
        if (detail.getAuthor() != null && detail.getAuthor().userId() != null) ids.add(detail.getAuthor().userId());
        Set<Long> withdrawn = lookup.findWithdrawn(ids);
        var builder = detail.toBuilder().recentReplies(mask(detail.getRecentReplies(), withdrawn));
        var author = detail.getAuthor();
        if (author != null && author.userId() != null && withdrawn.contains(author.userId())) {
            builder.author(new PostDetailResponse.PostAuthorDto(null, null, author.postedAsType(), safePostedAsId(author.postedAsType(), author.postedAsId())))
                    .user(new PostResponse.PostUserDto(null, label.get(), null));
        }
        return builder.build();
    }

    private Long safePostedAsId(String type, Long id) {
        return "TEAM".equals(type) || "ORGANIZATION".equals(type) ? id : null;
    }

    private List<Long> ids(List<PostResponse> posts) {
        var ids = new ArrayList<Long>();
        for (var post : posts) if (post.getAuthor() != null && post.getAuthor().userId() != null) ids.add(post.getAuthor().userId());
        return ids;
    }

    private List<PostResponse> mask(List<PostResponse> posts, Set<Long> withdrawn) {
        return posts.stream().map(post -> {
            var author = post.getAuthor();
            if (author == null || author.userId() == null || !withdrawn.contains(author.userId())) return post;
            return post.toBuilder()
                    .author(new PostResponse.PostAuthorDto(null, null, author.postedAsType(), safePostedAsId(author.postedAsType(), author.postedAsId())))
                    .user(new PostResponse.PostUserDto(null, label.get(), null)).build();
        }).toList();
    }
}
