package com.mannschaft.app.timeline.service;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.membership.authorship.AuthorDirectory;
import com.mannschaft.app.membership.authorship.AuthorRef;
import com.mannschaft.app.membership.authorship.AuthorScope;
import com.mannschaft.app.membership.authorship.AuthorView;
import com.mannschaft.app.membership.authorship.NameStyle;
import com.mannschaft.app.membership.authorship.ScopedAuthorResolver;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.PostStatus;
import com.mannschaft.app.timeline.PostedAsType;
import com.mannschaft.app.timeline.dto.PostDetailResponse;
import com.mannschaft.app.timeline.dto.PostResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * タイムライン投稿の投稿者表示と操作可否を組み立てる（名無しさん第1弾 CMP-261222-2300）。
 *
 * <h2>投稿者の表示（裁定 R1〜R5）</h2>
 * <ul>
 *   <li>TEAM / ORGANIZATION の投稿: 投稿者の在籍を正準の入口 {@link ScopedAuthorResolver} で投稿自身のスコープについて判定する。
 *       在籍していなければ名無し（{@code user.anonymous=true}、{@code user.id / displayName / avatarUrl}・
 *       {@code author.userId / socialProfileId}・個人の {@code postedAsId} をすべて null）。閲覧者（管理者を含む）で変えない。</li>
 *   <li>代理投稿（{@code postedAsType} が TEAM / ORGANIZATION）: 団体の名前・アイコン・ID（{@code postedAs}）は残し、
 *       個人の {@code author.userId / socialProfileId} と {@code user} は在籍中でも返さない。</li>
 *   <li>第1弾の外（PERSONAL・PUBLIC・VILLAGE・FRIEND_*）: 今と同じ（表示名・アバター・userId をそのまま返す）。</li>
 *   <li>システム投稿（{@code systemPostType} 非 null）: 投稿者を持たないので変えない。</li>
 * </ul>
 *
 * <h2>操作可否</h2>
 * <p>匿名化の<b>前</b>の生の投稿者 ID で {@link TimelinePostAccessGuard#managementFlags} を引き、行ごとに
 * {@code isMine / canEdit / canDelete} を載せる（名無しの行でも FE が ID を比べずにボタンを出せる）。</p>
 *
 * <h2>トランザクションの外で呼ぶ理由</h2>
 * <p>在籍の判定は membership・organization・auth の Repository を読む。timeline の {@code @Transactional} 入口
 * （{@code TimelinePostService}）の中から呼ぶと、入口が他ドメインの Repository へ届く（番人 D-3T の新規違反）。
 * そのため本クラスは {@code @Transactional} を持たず、Controller が Service の結果を受け取った後に呼ぶ
 * （{@link TimelineEffortReadGuard} と同じ作法）。判定の例外は握りつぶさず上へ投げ、本名へ倒さない（500）。</p>
 *
 * <p>照会は 1 回の組立てにつき定数回（在籍の解決 1 回・第1弾の外の名前とアバター各 1 回・スコープごとの操作資格）で、
 * 投稿の件数に比例しない。</p>
 */
@Component
@RequiredArgsConstructor
public class TimelinePostAuthorDecorator {

    /** 第1弾の外の投稿で、投稿者のユーザーが引けないときの表示名（今と同じ。第1弾の面では使わない）。 */
    private static final String UNKNOWN_USER_NAME = "不明なユーザー";

    private final ScopedAuthorResolver scopedAuthorResolver;
    private final NameResolverService nameResolverService;
    private final TimelinePostAccessGuard postAccessGuard;

    /**
     * 一覧の投稿へ投稿者の表示と操作可否を載せる（順序・件数はそのまま）。
     *
     * @param posts    Service が返した投稿（{@code author} は生の値）
     * @param viewerId 閲覧者
     * @return 組立て済みの投稿
     */
    public List<PostResponse> decorate(List<PostResponse> posts, Long viewerId) {
        if (posts == null || posts.isEmpty()) {
            return posts;
        }
        Set<AuthorRef> refs = new HashSet<>();
        Set<Long> outOfScopeUserIds = new HashSet<>();
        List<TimelinePostAccessGuard.ManagementTarget> targets = new ArrayList<>(posts.size());
        for (PostResponse p : posts) {
            Long authorId = p.getAuthor() == null ? null : p.getAuthor().userId();
            PostScopeType scopeType = scopeTypeOf(p.getScope() == null ? null : p.getScope().scopeType());
            Long scopeId = p.getScope() == null ? null : p.getScope().scopeId();
            targets.add(new TimelinePostAccessGuard.ManagementTarget(authorId, scopeType, scopeId,
                    statusOf(p.getContent() == null ? null : p.getContent().status())));
            if (p.getSystemPostType() != null || authorId == null) {
                continue;
            }
            AuthorScope scope = authorScope(scopeType, scopeId);
            if (scope == null) {
                outOfScopeUserIds.add(authorId);
            } else if (!isGroupPostedAs(p.getAuthor().postedAsType())) {
                refs.add(new AuthorRef(scope, authorId));
            }
        }
        AuthorDirectory directory = scopedAuthorResolver.resolve(refs, NameStyle.DISPLAY_NAME);
        Map<Long, String> names = outOfScopeUserIds.isEmpty()
                ? Map.of() : nameResolverService.resolveUserDisplayNames(outOfScopeUserIds);
        Map<Long, String> avatars = outOfScopeUserIds.isEmpty()
                ? Map.of() : nameResolverService.resolveUserAvatarUrls(outOfScopeUserIds);
        List<TimelinePostAccessGuard.ManagementFlags> flags = postAccessGuard.managementFlags(viewerId, targets);

        List<PostResponse> result = new ArrayList<>(posts.size());
        for (int i = 0; i < posts.size(); i++) {
            PostResponse p = posts.get(i);
            TimelinePostAccessGuard.ManagementFlags f = flags.get(i);
            PostResponse.PostResponseBuilder builder = p.toBuilder()
                    .mine(f.mine()).canEdit(f.canEdit()).canDelete(f.canDelete());
            PostResponse.PostAuthorDto author = p.getAuthor();
            if (p.getSystemPostType() != null || author == null || author.userId() == null) {
                result.add(builder.user(null).build());
                continue;
            }
            Long authorId = author.userId();
            AuthorScope scope = authorScope(targets.get(i).scopeType(), targets.get(i).scopeId());
            if (scope == null) {
                // 第1弾の外: 今と同じ
                builder.user(new PostResponse.PostUserDto(authorId,
                        names.getOrDefault(authorId, UNKNOWN_USER_NAME), avatars.get(authorId)));
            } else if (isGroupPostedAs(author.postedAsType())) {
                // 代理投稿: 団体は postedAs に残し、個人の識別子は返さない
                builder.author(groupAuthor(author)).user(null);
            } else {
                AuthorView view = directory.get(scope, authorId);
                if (view.anonymous()) {
                    builder.author(new PostResponse.PostAuthorDto(null, null, author.postedAsType(), null))
                            .user(PostResponse.PostUserDto.ANONYMOUS);
                } else {
                    builder.user(new PostResponse.PostUserDto(view.userId(), view.displayName(), view.avatarUrl()));
                }
            }
            result.add(builder.build());
        }
        return result;
    }

    /** 1 件の投稿へ投稿者の表示と操作可否を載せる（更新・ピン留めの応答。一覧と同じ組立て）。 */
    public PostResponse decorate(PostResponse post, Long viewerId) {
        return post == null ? null : decorate(List.of(post), viewerId).get(0);
    }

    /**
     * 投稿詳細の投稿者を一覧と同じ規則で匿名化し、操作可否を載せる（直近のリプライも一覧と同じ組立て）。
     *
     * @param detail   Service が返した詳細（{@code author} は生の値）
     * @param viewerId 閲覧者
     * @return 組立て済みの詳細（null なら null）
     */
    public PostDetailResponse decorate(PostDetailResponse detail, Long viewerId) {
        if (detail == null) {
            return null;
        }
        PostDetailResponse.PostAuthorDto author = detail.getAuthor();
        PostResponse probe = PostResponse.builder()
                .id(detail.getId())
                .scope(detail.getScope() == null ? null
                        : new PostResponse.PostScopeDto(detail.getScope().scopeType(), detail.getScope().scopeId()))
                .author(author == null ? null : new PostResponse.PostAuthorDto(author.userId(),
                        author.socialProfileId(), author.postedAsType(), author.postedAsId()))
                .content(detail.getContent() == null ? null : new PostResponse.PostContentDto(null, null, null,
                        detail.getContent().status(), null, null))
                .build();
        PostResponse decorated = decorate(probe, viewerId);
        PostResponse.PostAuthorDto a = decorated.getAuthor();
        return detail.toBuilder()
                .author(a == null ? null
                        : new PostDetailResponse.PostAuthorDto(a.userId(), a.socialProfileId(), a.postedAsType(),
                                a.postedAsId()))
                .mine(decorated.isMine()).canEdit(decorated.isCanEdit()).canDelete(decorated.isCanDelete())
                .recentReplies(decorate(detail.getRecentReplies(), viewerId))
                .build();
    }

    private static PostResponse.PostAuthorDto groupAuthor(PostResponse.PostAuthorDto author) {
        return new PostResponse.PostAuthorDto(null, null, author.postedAsType(), author.postedAsId());
    }

    private static boolean isGroupPostedAs(String postedAsType) {
        return PostedAsType.TEAM.name().equals(postedAsType) || PostedAsType.ORGANIZATION.name().equals(postedAsType);
    }

    /** 第1弾の場（TEAM / ORGANIZATION）なら判定のスコープ、それ以外は null。 */
    private static AuthorScope authorScope(PostScopeType scopeType, Long scopeId) {
        if (scopeId == null) {
            return null;
        }
        if (scopeType == PostScopeType.TEAM) {
            return AuthorScope.team(scopeId);
        }
        if (scopeType == PostScopeType.ORGANIZATION) {
            return AuthorScope.organization(scopeId);
        }
        return null;
    }

    private static PostScopeType scopeTypeOf(String name) {
        if (name == null) {
            return null;
        }
        try {
            return PostScopeType.valueOf(name);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("タイムライン投稿のスコープ種別が不正です: " + name, e);
        }
    }

    private static PostStatus statusOf(String name) {
        return name == null ? null : PostStatus.valueOf(name);
    }
}
