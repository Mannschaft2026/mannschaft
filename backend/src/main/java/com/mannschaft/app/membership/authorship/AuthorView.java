package com.mannschaft.app.membership.authorship;

/**
 * 投稿者の表示内容（名無しさん第1弾 CMP-261222-2300）。
 *
 * <p>在籍していれば {@code anonymous=false} で本名（または表示名）・アバター・userId を持つ。
 * 在籍していなければ {@link #ANONYMOUS}（名前・アバター・userId はすべて null）。
 * 「名無しさん」の文言は FE のロケール（{@code common.anonymousAuthor}）が正本で、BE は文字列を返さない。</p>
 *
 * @param anonymous   名無しなら true
 * @param userId      著者のユーザー ID（名無しなら null）
 * @param displayName 名前（名無しなら null）
 * @param avatarUrl   署名付きアバター表示 URL（未設定・名無し・URL 解決に失敗したときは null）
 */
public record AuthorView(boolean anonymous, Long userId, String displayName, String avatarUrl) {

    /** 名無しの表示内容。名前・アバター・userId を持たない。 */
    public static final AuthorView ANONYMOUS = new AuthorView(true, null, null, null);

    /**
     * 名無しの値に識別子が混ざらないことを保証する。
     *
     * @throws IllegalArgumentException 名無しなのに userId・名前・アバターのいずれかを持つとき
     */
    public AuthorView {
        if (anonymous && (userId != null || displayName != null || avatarUrl != null)) {
            throw new IllegalArgumentException("名無しの AuthorView は userId・名前・アバターを持てません");
        }
    }

    /** 在籍している著者の表示内容を作る。 */
    public static AuthorView named(Long userId, String displayName, String avatarUrl) {
        if (userId == null) {
            throw new IllegalArgumentException("在籍している著者の userId は必須です");
        }
        return new AuthorView(false, userId, displayName, avatarUrl);
    }
}
