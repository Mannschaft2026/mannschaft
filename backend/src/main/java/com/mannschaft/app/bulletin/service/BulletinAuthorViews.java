package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.membership.authorship.AuthorDirectory;
import com.mannschaft.app.membership.authorship.AuthorRef;
import com.mannschaft.app.membership.authorship.AuthorScope;
import com.mannschaft.app.membership.authorship.AuthorView;
import com.mannschaft.app.membership.authorship.NameStyle;
import com.mannschaft.app.membership.authorship.ScopedAuthorResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 掲示板の投稿者表示の振り分け（名無しさん第1弾 CMP-261222-2300）。
 *
 * <p>チーム・組織の掲示板は、書いた物が置かれたスコープの在籍で決める（{@link ScopedAuthorResolver}）。
 * 村・大会・個人の掲示板は第1弾の対象外で、従来どおり利用者の表示名を引く。</p>
 */
@Component
@RequiredArgsConstructor
public class BulletinAuthorViews {

    private static final String UNKNOWN_USER_DISPLAY_NAME = "不明なユーザー";

    private final ScopedAuthorResolver scopedAuthorResolver;
    private final NameResolverService nameResolverService;

    /** 解決したい1行分（書いた物のスコープと著者）。 */
    public record Row(ScopeType scopeType, Long scopeId, Long userId) {
    }

    /** 解決結果。{@link #get} は著者 ID が null でない行にだけ使う。 */
    public static final class Authors {
        private final AuthorDirectory scoped;
        private final Map<Long, AuthorView> others;

        private Authors(AuthorDirectory scoped, Map<Long, AuthorView> others) {
            this.scoped = scoped;
            this.others = others;
        }

        public AuthorView get(ScopeType scopeType, Long scopeId, Long userId) {
            if (isNanashiScope(scopeType)) {
                return scoped.get(toAuthorScope(scopeType, scopeId), userId);
            }
            return others.getOrDefault(userId, AuthorView.ANONYMOUS);
        }
    }

    /** 名無しさんの判定をする掲示板（チーム・組織）か。 */
    public static boolean isNanashiScope(ScopeType scopeType) {
        return scopeType == ScopeType.TEAM || scopeType == ScopeType.ORGANIZATION;
    }

    /** 一覧1回分の著者をまとめて解決する（行ごとに呼ばない）。 */
    public Authors resolve(Collection<Row> rows) {
        List<AuthorRef> refs = rows.stream()
                .filter(row -> row.userId() != null && isNanashiScope(row.scopeType()))
                .map(row -> new AuthorRef(toAuthorScope(row.scopeType(), row.scopeId()), row.userId()))
                .distinct()
                .toList();
        Set<Long> otherIds = rows.stream()
                .filter(row -> row.userId() != null && !isNanashiScope(row.scopeType()))
                .map(Row::userId)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        AuthorDirectory scoped = refs.isEmpty()
                ? AuthorDirectory.empty()
                : scopedAuthorResolver.resolve(refs, NameStyle.DISPLAY_NAME);
        Map<Long, AuthorView> others = Map.of();
        if (!otherIds.isEmpty()) {
            Map<Long, String> names = nameResolverService.resolveUserDisplayNames(otherIds);
            Map<Long, String> avatars = nameResolverService.resolveUserAvatarUrls(otherIds);
            others = otherIds.stream().collect(Collectors.toMap(id -> id, id -> {
                String name = names.get(id);
                return AuthorView.named(id,
                        name == null || name.isBlank() ? UNKNOWN_USER_DISPLAY_NAME : name, avatars.get(id));
            }));
        }
        return new Authors(scoped, others);
    }

    /**
     * ID だけを返す行（添付の作成者・リアクションの押下者）のうち、名無しにする利用者 ID。
     * チーム・組織以外の掲示板では常に空。
     */
    public Set<Long> anonymousUserIds(ScopeType scopeType, Long scopeId, Collection<Long> userIds) {
        if (!isNanashiScope(scopeType)) {
            return Set.of();
        }
        List<Long> ids = userIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Set.of();
        }
        AuthorScope scope = toAuthorScope(scopeType, scopeId);
        AuthorDirectory directory = scopedAuthorResolver.resolveInScope(scope, ids, NameStyle.DISPLAY_NAME);
        return ids.stream()
                .filter(id -> directory.get(scope, id).anonymous())
                .collect(Collectors.toSet());
    }

    private static AuthorScope toAuthorScope(ScopeType scopeType, Long scopeId) {
        return scopeType == ScopeType.TEAM ? AuthorScope.team(scopeId) : AuthorScope.organization(scopeId);
    }
}
