package com.mannschaft.app.membership.authorship;

/**
 * 判定したい（スコープ, 著者）の組（名無しさん第1弾 CMP-261222-2300）。
 *
 * <p>著者 ID が null の行（システム投稿・著者が物理削除で外れた行など）も作ってよい。
 * その組は判定せず {@link AuthorView#ANONYMOUS} になる。</p>
 *
 * @param scope  書いた物が置かれたスコープ（必須）
 * @param userId 著者のユーザー ID（null 可）
 */
public record AuthorRef(AuthorScope scope, Long userId) {

    /**
     * スコープは必須。
     *
     * @throws IllegalArgumentException スコープが null のとき
     */
    public AuthorRef {
        if (scope == null) {
            throw new IllegalArgumentException("AuthorRef のスコープは必須です");
        }
    }
}
