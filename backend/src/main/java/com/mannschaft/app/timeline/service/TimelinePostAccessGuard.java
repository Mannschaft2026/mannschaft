package com.mannschaft.app.timeline.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.PostStatus;
import com.mannschaft.app.timeline.TimelineErrorCode;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * タイムライン投稿の管理操作（編集・削除・ピン留め）の認可ゲート（CMP-261216-0924。マスター裁定 D2・D3・D5）。
 *
 * <h2>判定順（F04.1「タイムライン投稿の管理操作の期待値表」）</h2>
 * <ol>
 *   <li>投稿が不在・削除済み → 404 {@link TimelineErrorCode#POST_NOT_FOUND}</li>
 *   <li>呼び出し者に見えず（{@link TimelinePostVisibilityAccessGuard#isVisible}）、D3 の例外にも当たらない → 404
 *       （不在と同じ応答にして存在を秘匿する）。例外は「本人による自分の投稿の削除（所属を外れていても）」と
 *       「ADMIN・MANAGE_POSTS 付き DEPUTY_ADMIN による自スコープの HIDDEN 投稿の操作（削除・ピン留めは可、編集は 3 で 403）」</li>
 *   <li>資格なし → 403 {@link TimelineErrorCode#NOT_POST_OWNER}</li>
 *   <li>努力由来の投稿の既存の操作禁止（呼び出し側の {@code TimelineEffortOperationGuard}）</li>
 * </ol>
 *
 * <h2>資格（TEAM・ORGANIZATION）</h2>
 * <ul>
 *   <li>編集: 本人のみ。MANAGE_POSTS は不要だが、そのスコープに在籍していること（D5）。HIDDEN は本人でも不可</li>
 *   <li>削除: 本人、または在籍する ADMIN・MANAGE_POSTS 付き DEPUTY_ADMIN（D2。仕様の MANAGE_TIMELINE は新設しない）</li>
 *   <li>ピン留め: 在籍する ADMIN・MANAGE_POSTS 付き DEPUTY_ADMIN のみ（本人のピン留めは廃止）</li>
 * </ul>
 * <p>PUBLIC・PERSONAL・VILLAGE・FRIEND_* は管理者の概念が無いため、従来どおり本人だけに許す
 * （PUBLIC の SYSTEM_ADMIN によるモデレーションは別行で扱う）。</p>
 *
 * <h2>トランザクションの外で見る理由</h2>
 * <p>判定順 1・2（{@link #requireReachableForManagement}）は Controller から書き込みトランザクションの外で呼び、
 * 到達できた投稿を {@code TimelinePostService} の管理操作へ渡す（投稿の取得はこの 1 回だけ。Service はトランザクションの中で
 * 取り直さず、変える列だけを条件付きの UPDATE で書く）。Service の管理操作を Controller 以外から呼べないことは
 * 番人 {@code TimelinePostManagementEntryArchTest} が固定する。
 * 可視性判定は配下配信（組織階層）と村の在籍を引くため、書き込みトランザクションの中で呼ぶと、
 * 投稿の更新・削除・ピン留めの入口が他ドメインの Repository へ新たに届く（番人 D-3T の新規違反）。
 * ブログの非公開記事の管理者判定（{@code BlogScopeAccessGuard#isScopeManager}）と同じ作法である。
 * 資格の判定（3）はトランザクションの中で、越境読み取り専用の認可境界 {@link ScopeContentAccessGate} だけを使う。</p>
 *
 * <p><b>BOLA 対策</b>: 判定に使うスコープは常に DB に永続化された投稿自身のスコープである。</p>
 */
@Service
@RequiredArgsConstructor
public class TimelinePostAccessGuard {

    /** 削除・ピン留めを DEPUTY_ADMIN に委ねる権限（D2: 仕様の MANAGE_TIMELINE は新設せず既存の権限を流用）。 */
    static final String MANAGE_POSTS = "MANAGE_POSTS";

    /** 管理操作の種別。 */
    public enum ManagementOperation {
        /** 本文の編集。 */
        EDIT,
        /** 論理削除。 */
        DELETE,
        /** ピン留め・解除。 */
        PIN
    }

    private final TimelinePostRepository postRepository;
    private final TimelinePostVisibilityAccessGuard postVisibilityGuard;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 判定順 1・2: 投稿が存在し、呼び出し者から管理操作の対象として到達できることを検証する。
     * 書き込みトランザクションの外（Controller）から呼ぶ。
     *
     * <p>到達できた投稿をそのまま返す。呼び出し側はこれを {@code TimelinePostService} の管理操作へ渡し、
     * 同じ投稿をトランザクションの中で取り直さない（検分の性能条件「同じ投稿の重複取得を追加しない」）。</p>
     *
     * @param postId    投稿 ID
     * @param userId    呼び出し者
     * @param operation 管理操作
     * @return 到達できた投稿（{@link ReachableTimelinePost}。トランザクションの外で取得したため永続化文脈から切り離されている）
     * @throws BusinessException 不在・削除済み、または見えず D3 の例外にも当たらない場合（POST_NOT_FOUND）
     */
    public ReachableTimelinePost requireReachableForManagement(Long postId, Long userId, ManagementOperation operation) {
        TimelinePostEntity post = postRepository.findById(postId)
                .orElseThrow(() -> new BusinessException(TimelineErrorCode.POST_NOT_FOUND));
        if (post.getDeletedAt() != null) {
            throw new BusinessException(TimelineErrorCode.POST_NOT_FOUND);
        }
        if (postVisibilityGuard.isVisible(post, userId)) {
            return new ReachableTimelinePost(post, operation);
        }
        if (operation == ManagementOperation.DELETE && isAuthor(userId, post)) {
            // D3: 所属を外れた本人も、見えなくなった自分の投稿を削除できる
            return new ReachableTimelinePost(post, operation);
        }
        if (post.getStatus() == PostStatus.HIDDEN && isScopeManager(userId, post)) {
            // D3: 管理者は自スコープの HIDDEN 投稿を削除できる。到達は全操作に認め、編集は判定順 3 で 403 に、
            // ピン留めは改修前の挙動（管理者に許可）のまま判定順 3 で通す（AC-10 改2 の期待値表）
            return new ReachableTimelinePost(post, operation);
        }
        throw new BusinessException(TimelineErrorCode.POST_NOT_FOUND);
    }

    /** 判定順 3（編集）: 本人のみ。TEAM・ORGANIZATION では在籍を要する。HIDDEN は本人でも不可。 */
    void checkCanEdit(Long userId, TimelinePostEntity post) {
        if (!isAuthor(userId, post) || post.getStatus() == PostStatus.HIDDEN) {
            throw new BusinessException(TimelineErrorCode.NOT_POST_OWNER);
        }
        if (isTeamOrOrganizationScope(post.getScopeType())
                && !scopeContentAccessGate.isMemberForWrite(userId, post.getScopeId(), post.getScopeType().name())) {
            throw new BusinessException(TimelineErrorCode.NOT_POST_OWNER);
        }
    }

    /** 判定順 3（削除）: 本人、または TEAM・ORGANIZATION の在籍する ADMIN・MANAGE_POSTS 付き DEPUTY_ADMIN。 */
    void checkCanDelete(Long userId, TimelinePostEntity post) {
        if (isAuthor(userId, post) || isScopeManager(userId, post)) {
            return;
        }
        throw new BusinessException(TimelineErrorCode.NOT_POST_OWNER);
    }

    /**
     * 判定順 3（ピン留め）: TEAM・ORGANIZATION は在籍する ADMIN・MANAGE_POSTS 付き DEPUTY_ADMIN のみ。
     * 管理者の概念が無いスコープは従来どおり本人。
     */
    void checkCanPin(Long userId, TimelinePostEntity post) {
        if (isTeamOrOrganizationScope(post.getScopeType())) {
            if (isScopeManager(userId, post)) {
                return;
            }
            throw new BusinessException(TimelineErrorCode.NOT_POST_OWNER);
        }
        if (!isAuthor(userId, post)) {
            throw new BusinessException(TimelineErrorCode.NOT_POST_OWNER);
        }
    }

    private boolean isAuthor(Long userId, TimelinePostEntity post) {
        return userId != null && userId.equals(post.getUserId());
    }

    /**
     * TEAM・ORGANIZATION の在籍する ADMIN、または MANAGE_POSTS 付き DEPUTY_ADMIN か。
     * 在籍を外れて user_roles だけが残った元管理者は管理者扱いしない。
     */
    private boolean isScopeManager(Long userId, TimelinePostEntity post) {
        if (userId == null || !isTeamOrOrganizationScope(post.getScopeType())) {
            return false;
        }
        String scopeType = post.getScopeType().name();
        return scopeContentAccessGate.isMemberForWrite(userId, post.getScopeId(), scopeType)
                && scopeContentAccessGate.hasScopeAdminOrPermission(userId, post.getScopeId(), scopeType, MANAGE_POSTS);
    }

    private boolean isTeamOrOrganizationScope(PostScopeType scopeType) {
        return scopeType == PostScopeType.TEAM || scopeType == PostScopeType.ORGANIZATION;
    }
}
