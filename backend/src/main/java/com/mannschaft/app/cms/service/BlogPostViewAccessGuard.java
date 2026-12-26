package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.common.visibility.VisibilityErrorCode;

/**
 * ブログ記事の存在オラクル対策（閲覧: CMP-261124-2156、書込: CMP-261125-2033）。
 *
 * <p>記事を ID・slug で引く経路で、閲覧不可（他人の下書き等）を {@code 403} のまま返すと
 * 「その ID・slug の記事が存在する」ことが判ってしまう。{@link ContentVisibilityChecker#assertCanView} の
 * 閲覧不可（{@link VisibilityErrorCode#VISIBILITY_001}）と対象不在（{@link VisibilityErrorCode#VISIBILITY_004}）を、
 * 記事の不存在と同一の {@link CmsErrorCode#POST_NOT_FOUND}（404 CMS_001）に畳む。
 * それ以外の {@link BusinessException}（{@code VISIBILITY_002}/{@code 003} 等）はそのまま伝播させる。</p>
 *
 * <p><b>書込の門</b>（{@link #assertWritableOrHide}）: 編集・削除・公開・プレビュートークンなど書込系の ID 経路は、
 * 判定を次の3段で行う（順序厳守）。</p>
 * <ol>
 *   <li>書込可（個人記事は作者本人、チーム/組織記事はそのスコープの ADMIN と {@code MANAGE_CONTENT} を持つ
 *       DEPUTY_ADMIN。作者本人でも MEMBER は通さない。CMP-261207-0832）→ 通す。
 *       <b>閲覧判定はしない</b>（スコープ管理者は F00 上は他人の下書きを閲覧できないが、編集はできる。
 *       閲覧判定を前に置くと管理者の編集が壊れる）。</li>
 *   <li>書込不可で閲覧不可 → 不存在と同一の 404（既定は CMS_001、メディアアップロード URL 発行は STORAGE_005）。
 *       「閲覧可」は読取の詳細経路と揃え、記事の属するスコープ（チーム/組織）を閲覧できること（論理削除・アーカイブ・
 *       不存在のスコープは閲覧不可）と記事自体を閲覧できることの両方を求める。</li>
 *   <li>書込不可で閲覧可 → 403（既定は COMMON_002。public-visible は PUBLIC_011）。</li>
 * </ol>
 * <p>書込可否の判定は本クラスの {@link #canWrite} が唯一の正本である（旧 {@code checkWriteAccess} の重複3か所を
 * 一本化した）。スコープ管理者の判定は {@link AccessControlService#hasAdminOrPermissionInScope}
 * （ADMIN、または {@code MANAGE_CONTENT} を持つ DEPUTY_ADMIN）を使う（CMP-261207-0832。旧来は
 * {@code isAdminOrAbove} で、DEPUTY_ADMIN なら権限を問わず通していた。CMP-261202-1138 を統合）。
 * 非活性ユーザーは false になる。</p>
 *
 * <p>{@code @Transactional} の中から呼ばれるため、捕捉した例外は握りつぶさず、
 * 直ちに新しい {@link BusinessException} を投げ直す（処理を継続しない）。</p>
 *
 * <p>書込の門の閲覧判定は、例外を投げない {@link ContentVisibilityChecker#canView}（F00 の同じ判定本体）で行う。
 * 理由は2つ。①{@code assertCanView} は拒否時に監査ログ（auth ドメインの {@code AuditLogRepository}）へ書くため、
 * cms の書込トランザクションから他ドメインの Repository に届き、番人 D-3T（
 * {@code CrossDomainTransactionalTransitiveArchTest}）に反する。②一括操作は skip した後も処理を続けるため、
 * 例外でトランザクションを rollback-only にできない（{@link #writableOrSkipHidden}）。書込の拒否は従来も監査ログを
 * 書いていない（403 を返すだけ）ので、監査の範囲は変わらない。</p>
 *
 * <p>名前の {@code *AccessGuard} は認可クラスの命名規約（{@code AuthzControllerGuardArchTest} が認可シグナルとして
 * 認識する）に従う。本クラスは F00 可視性判定と書込認可を呼ぶ認可の入口である。</p>
 */
final class BlogPostViewAccessGuard {

    /** チーム・組織のブログへ直接書くのに DEPUTY_ADMIN が要する権限（F06.1 §2）。 */
    static final String MANAGE_CONTENT = "MANAGE_CONTENT";

    private BlogPostViewAccessGuard() {
    }

    /**
     * 記事の閲覧可否を判定し、閲覧不可・不在なら {@link CmsErrorCode#POST_NOT_FOUND} を投げる。
     *
     * @param checker      F00 可視性判定
     * @param postId       記事ID
     * @param viewerUserId 閲覧者ID（未認証は null）
     */
    static void assertCanViewOrNotFound(ContentVisibilityChecker checker, Long postId, Long viewerUserId) {
        try {
            checker.assertCanView(ReferenceType.BLOG_POST, postId, viewerUserId);
        } catch (BusinessException e) {
            if (isNotViewable(e)) {
                throw new BusinessException(CmsErrorCode.POST_NOT_FOUND);
            }
            throw e;
        }
    }

    /**
     * 記事に書き込めるか。
     *
     * <p>チーム・組織の記事は、そのスコープの管理者（ADMIN、または {@code MANAGE_CONTENT} を持つ DEPUTY_ADMIN）だけが
     * 書き込める。<b>作者本人であることでは通さない</b>（掲載申請モデル。CMP-261206-2032 / CMP-261207-0832。部員は
     * 個人ブログに書いて掲載申請する）。チームを優先し、無ければ組織で判定する。個人ブログ（チーム・組織とも無い）は
     * 作者本人だけが書き込める。判定は {@link #isScopeManager} と同じ。</p>
     *
     * @param accessControlService ロール判定
     * @param post                 対象記事
     * @param actorUserId          操作ユーザーID
     * @return 書込可なら true
     */
    static boolean canWrite(AccessControlService accessControlService, BlogPostEntity post, Long actorUserId) {
        if (actorUserId == null) {
            return false;
        }
        if (post.getTeamId() != null) {
            return isScopeManager(accessControlService, actorUserId, post.getTeamId(), "TEAM");
        }
        if (post.getOrganizationId() != null) {
            return isScopeManager(accessControlService, actorUserId, post.getOrganizationId(), "ORGANIZATION");
        }
        return actorUserId.equals(post.getAuthorId());
    }

    /**
     * チーム・組織のブログへ直接書けるスコープ管理者か（ADMIN、または {@code MANAGE_CONTENT} を持つ DEPUTY_ADMIN。
     * SYSTEM_ADMIN 単独は含めない）。判定の型は掲示板の {@code BulletinAccessGuard#requireManageContent} と同じ
     * （F06.1「ブログ公開フロー」。CMP-261207-0832）。
     *
     * @param accessControlService ロール判定
     * @param actorUserId          操作ユーザーID
     * @param scopeId              チーム ID または組織 ID
     * @param scopeType            {@code "TEAM"} または {@code "ORGANIZATION"}
     * @return スコープ管理者なら true
     */
    static boolean isScopeManager(AccessControlService accessControlService, Long actorUserId, Long scopeId,
                                  String scopeType) {
        return actorUserId != null
                && accessControlService.hasAdminOrDelegatedPermissionInScope(actorUserId, scopeId, scopeType, MANAGE_CONTENT);
    }

    /**
     * 書込の門。書込可なら通し、書込不可なら閲覧可否で 404 CMS_001（閲覧不可）か 403 COMMON_002（閲覧可）を投げる。
     *
     * <p><b>写しの書込封鎖</b>（CMP-261207-0834。F06.1「5. ビジネスロジック」3a）: 書込可の者でも、対象が掲載版の行
     * （写し）なら 409 {@code CMS_008} にする（{@link #assertNotPublicationCopy}）。封鎖は書込可の判定の<b>後</b>に置く。
     * 書けない者には従来どおり 403／404 を返し、写しかどうかを漏らさない（AC-46b）。写しの取り下げは本メソッドを使わず、
     * 書込可否を渡す下位版で判定する（取り下げは写しに対して許す唯一の書込）。</p>
     *
     * @param checker              F00 可視性判定
     * @param accessControlService ロール判定
     * @param post                 対象記事
     * @param actorUserId          操作ユーザーID
     */
    static void assertWritableOrHide(ContentVisibilityChecker checker, AccessControlService accessControlService,
                                     BlogPostEntity post, Long actorUserId) {
        assertWritableOrHide(checker, post, actorUserId,
                canWrite(accessControlService, post, actorUserId), CommonErrorCode.COMMON_002);
        assertNotPublicationCopy(post);
    }

    /**
     * 写し（掲載版の行）への書込を封鎖する（CMP-261207-0834。AC-44・45・46a）。写しの中身は承認・再申請の承認だけが
     * 変え、編集・状態変更・復元・複製・プレビュー発行・公開ページ表示の切替・削除・画像のアップロード・一括操作は、
     * 書込可の者でも 409 {@code CMS_008}。<b>書込の門を通った後に呼ぶ</b>（書けない者に 409 を返して写しかどうかを
     * 漏らさないため）。
     *
     * @param post 対象記事
     */
    static void assertNotPublicationCopy(BlogPostEntity post) {
        if (post.isPublicationCopy()) {
            throw new BusinessException(CmsErrorCode.INVALID_STATUS_TRANSITION);
        }
    }

    /**
     * 書込の門の下位版。書込可否と、閲覧可で書込不可のときの 403 例外を呼び出し側が決める
     * （public-visible は作者のみ書込可・403 は PUBLIC_011）。
     *
     * @param checker     F00 可視性判定
     * @param post        対象記事
     * @param actorUserId 操作ユーザーID
     * @param writable    書込可か
     * @param forbidden   閲覧可で書込不可のときに投げるエラーコード
     */
    static void assertWritableOrHide(ContentVisibilityChecker checker, BlogPostEntity post, Long actorUserId,
                                     boolean writable, ErrorCode forbidden) {
        assertWritableOrHide(checker, post, actorUserId, writable, forbidden, CmsErrorCode.POST_NOT_FOUND);
    }

    /** 書込の門。不存在のエラーコードが異なる経路にも同じ書込・可視性の判定順を適用する。 */
    static void assertWritableOrHide(ContentVisibilityChecker checker, BlogPostEntity post, Long actorUserId,
                                     boolean writable, ErrorCode forbidden, ErrorCode notFound) {
        if (writable) {
            return;
        }
        if (!isViewable(checker, post, actorUserId)) {
            throw new BusinessException(notFound);
        }
        throw new BusinessException(forbidden);
    }

    /**
     * 一括操作用の書込の門。書込可なら true、書込不可で閲覧不可なら false（呼び出し側は不存在 ID と同じく
     * skipped に入れる）、書込不可で閲覧可なら 403 COMMON_002 を投げて全体を中断させる。書込可でも写しなら
     * 409 {@code CMS_008} を投げて全体を中断させる（CMP-261207-0834。AC-46a。先に処理した記事の変更も巻き戻る）。
     *
     * @param checker              F00 可視性判定
     * @param accessControlService ロール判定
     * @param post                 対象記事
     * @param actorUserId          操作ユーザーID
     * @return 書込可なら true、閲覧不可で skip すべきなら false
     */
    static boolean writableOrSkipHidden(ContentVisibilityChecker checker, AccessControlService accessControlService,
                                        BlogPostEntity post, Long actorUserId) {
        if (canWrite(accessControlService, post, actorUserId)) {
            assertNotPublicationCopy(post);
            return true;
        }
        if (!isViewable(checker, post, actorUserId)) {
            return false;
        }
        throw new BusinessException(CommonErrorCode.COMMON_002);
    }

    /**
     * 書込できない者にとって記事が「閲覧可」か（書込の門の2段目）。読取の詳細経路と揃え、
     * 記事が属するスコープ（チーム優先→組織）を閲覧できること（F00 TEAM/ORGANIZATION。論理削除・アーカイブ・
     * 不存在のスコープは閲覧不可）と、記事自体を閲覧できること（F00 BLOG_POST）の両方を求める。
     * 個人ブログはスコープ判定を持たない。どちらも例外を投げない {@link ContentVisibilityChecker#canView} で判定する。
     */
    private static boolean isViewable(ContentVisibilityChecker checker, BlogPostEntity post, Long actorUserId) {
        if (post.getTeamId() != null) {
            if (!checker.canView(ReferenceType.TEAM, post.getTeamId(), actorUserId)) {
                return false;
            }
        } else if (post.getOrganizationId() != null
                && !checker.canView(ReferenceType.ORGANIZATION, post.getOrganizationId(), actorUserId)) {
            return false;
        }
        return checker.canView(ReferenceType.BLOG_POST, post.getId(), actorUserId);
    }

    private static boolean isNotViewable(BusinessException e) {
        return e.getErrorCode() == VisibilityErrorCode.VISIBILITY_001
                || e.getErrorCode() == VisibilityErrorCode.VISIBILITY_004;
    }
}
