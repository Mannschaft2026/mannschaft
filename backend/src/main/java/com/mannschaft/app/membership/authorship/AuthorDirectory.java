package com.mannschaft.app.membership.authorship;

import java.util.Map;

/**
 * 解決済みの（スコープ, 著者）→ 表示内容の対応（名無しさん第1弾 CMP-261222-2300）。
 *
 * <p>引けない組（判定対象に渡していない組・著者 null・在籍していない組）はすべて
 * {@link AuthorView#ANONYMOUS} を返す。null は返さない（本名へ倒れる取りこぼしを作らないため）。</p>
 */
public final class AuthorDirectory {

    private static final AuthorDirectory EMPTY = new AuthorDirectory(Map.of());

    private final Map<AuthorRef, AuthorView> named;

    private AuthorDirectory(Map<AuthorRef, AuthorView> named) {
        this.named = named;
    }

    /** 在籍者がいない（全員名無しの）対応を返す。 */
    public static AuthorDirectory empty() {
        return EMPTY;
    }

    /** 在籍している組だけを渡して作る（渡さなかった組は名無し）。 */
    static AuthorDirectory of(Map<AuthorRef, AuthorView> named) {
        return named.isEmpty() ? EMPTY : new AuthorDirectory(Map.copyOf(named));
    }

    /**
     * スコープと著者 ID で表示内容を引く。
     *
     * @param scope  書いた物が置かれたスコープ
     * @param userId 著者のユーザー ID（null なら名無し）
     * @return 表示内容（在籍していなければ {@link AuthorView#ANONYMOUS}）
     */
    public AuthorView get(AuthorScope scope, Long userId) {
        if (scope == null || userId == null) {
            return AuthorView.ANONYMOUS;
        }
        return named.getOrDefault(new AuthorRef(scope, userId), AuthorView.ANONYMOUS);
    }

    /**
     * 組で表示内容を引く。
     *
     * @param ref （スコープ, 著者）の組
     * @return 表示内容（在籍していなければ {@link AuthorView#ANONYMOUS}）
     */
    public AuthorView get(AuthorRef ref) {
        return ref == null ? AuthorView.ANONYMOUS : get(ref.scope(), ref.userId());
    }
}
