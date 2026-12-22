package com.mannschaft.app.publicview.controller;

import com.mannschaft.app.cms.service.BlogPostIdReadGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.IntentionallyPublic;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.publicview.dto.PublicPostCommentRequest;
import com.mannschaft.app.publicview.dto.PublicPostCommentResponse;
import com.mannschaft.app.publicview.error.PublicViewErrorCode;
import com.mannschaft.app.publicview.service.PublicPostCommentResponseAssembler;
import com.mannschaft.app.publicview.service.PublicPostCommentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * F19.1 Phase 6-B: 公開投稿コメント Controller。
 *
 * <p>設計書: docs/features/F19.1_public_pages_identity_disclosure.md §6.7 Phase 6-B</p>
 *
 * <p><strong>アクセス制御:</strong></p>
 * <ul>
 *   <li>GET（一覧）: 未ログインでも閲覧可能（SecurityConfig で permitAll 設定済み）</li>
 *   <li>POST（投稿）: ログイン済みユーザーのみ（Spring Security のデフォルト認証要求）</li>
 *   <li>DELETE（削除）: ログイン済みユーザーのみ（投稿者本人 or ADMIN はサービス層で判定）</li>
 * </ul>
 *
 * <p>レート制限は {@link com.mannschaft.app.publicview.filter.PublicApiRateLimitFilter} が担う。</p>
 *
 * <p><b>コメント対象の判定（CMP-261125-2120）</b>: 一覧・投稿は、サービスを呼ぶ前に
 * {@link BlogPostIdReadGate#isPublicCommentTarget} で「未ログイン公開ページの記事詳細で見える記事か」
 * （記事が PUBLIC・PUBLISHED・public_visible、スコープが公開状態〔PUBLIC・ACTIVE・未アーカイブ・未削除〕、
 * titleHidden の有料ゲートを満たす。個人記事は対象外）を判定し、見えない記事は不存在 ID と同一の
 * {@link PublicViewErrorCode#PUBLIC_008}（404）にする（存在オラクル対策）。判定は他ドメイン（cms / team / organization /
 * payment）の Service をそれぞれの取引で呼ぶため、{@code @Transactional} を持つサービスの中ではなく、取引の外の
 * ここで呼ぶ（中から呼ぶと取引が越境する。D-3T 番人、CLAUDE.md DB 設計の原則 #5。{@code BlogScopeAccessGuard} と同じ方式）。
 * サービス側の {@code validatePublicPost}（記事自体の公開条件）は従来どおり残る。</p>
 */
@RestController
@RequestMapping("/api/v1/public/blog-posts/{postId}/comments")
@Tag(name = "公開投稿コメント API (F19.1 Phase 6-B)")
@RequiredArgsConstructor
public class PublicPostCommentController {

    private final PublicPostCommentService commentService;
    private final BlogPostIdReadGate blogPostIdReadGate;
    private final PublicPostCommentResponseAssembler responseAssembler;

    /**
     * 指定した公開投稿のコメント一覧を取得する（未ログインでも閲覧可能）。
     *
     * <p>SecurityConfig で {@code /api/v1/public/blog-posts/{postId}/comments} が permitAll に設定されている。</p>
     *
     *
     * <p><b>公開根拠（{@link IntentionallyPublic} メソッド付与）</b>:
     * 本エンドポイントは {@code SecurityConfig} で {@code permitAll()} 済み。</p>
     *
     * <p><b>根拠</b>:
     * SecurityConfig — requestMatchers(GET, "/api/v1/public/blog-posts/&#42;/comments").permitAll()
     * </p>
     *
     * <p><b>公開してよいと判断した理由</b>:
     * F19.1 Phase 6-B 公開投稿のコメント<b>一覧取得のみ</b>。公開ブログ記事に紐づく公開コメントを未ログイン訪問者にも見せることが公開ページの要件。
     * <b>クラス付与は不可</b>: 同クラスの {@code postComment}（POST）/ {@code deleteComment}（DELETE）
     * は<b>認証必須の書込</b>であり、クラスへ貼ると無認可書込を承認したことになる。
     * </p>
     *
     * <p>認可根治戦役 Wave5 監査済。</p>
     * @param postId   対象 BlogPost の ID
     * @param pageable ページネーション（デフォルト 20 件）
     * @return コメントのページ
     */
    @IntentionallyPublic("/api/v1/public/blog-posts/*/comments")
    @GetMapping
    @Operation(
            summary = "公開投稿コメント一覧取得（未ログイン公開）",
            description = "未ログインでも実行可能。公開ページの記事詳細で見える BlogPost（public_visible=true・"
                    + "visibility=PUBLIC・status=PUBLISHED で、チームまたは組織が公開状態〔PUBLIC・ACTIVE・未アーカイブ・"
                    + "未削除〕、titleHidden の有料ゲートを満たすもの。個人記事は対象外）のコメント一覧を返す。"
                    + " それ以外は不存在と同一の 404（PUBLIC_008）。"
                    + " 応答に作者のユーザー ID は含めず、閲覧者が有効な投稿者本人かどうかを mine で返す"
                    + "（未ログイン・他人・退会者の投稿は false）。")
    public ResponseEntity<Page<PublicPostCommentResponse>> getComments(
            @PathVariable Long postId,
            @PageableDefault(size = 20) Pageable pageable) {
        Long viewerUserId = SecurityUtils.getCurrentUserIdOrNull();
        assertCommentTarget(postId, viewerUserId);
        // CMP-261218-1621: 作者の表示名・有効判定と mine は、サービスの取引が閉じた後に組み立てる（作者 ID は返さない）
        return ResponseEntity.ok(responseAssembler.toResponses(commentService.getComments(postId, pageable), viewerUserId));
    }

    /**
     * ログイン済みユーザーがコメントを投稿する。
     *
     * <p>認証は Spring Security のデフォルト挙動（未認証時は 401）に委ねる。</p>
     *
     * @param postId         対象 BlogPost の ID
     * @param request        コメント投稿リクエスト
     * @param authentication Spring Security の認証情報
     * @return 作成されたコメント（201 Created）
     *
     * <p><b>認可方式（{@link AuthorizedInService} メソッド付与）</b>:
     * 本 Controller が {@link BlogPostIdReadGate#isPublicCommentTarget} で postId が公開ページの記事詳細で見える記事
     * （記事の公開条件・スコープの公開状態・titleHidden の有料ゲート。CMP-261125-2120）であることを検証し、
     * {@code PublicPostCommentService#postComment} が {@code validatePublicPost} で記事自体の公開条件を再確認し、authorId は {@code SecurityUtils.getCurrentUserId()} に束縛される。
     * 認可根治戦役 Wave6 監査済。</p>
     */
    @AuthorizedInService
    @PostMapping
    @Operation(
            summary = "公開投稿コメント投稿（ログイン必須）",
            description = "ログイン済みユーザーのみ実行可能。"
                    + " 対象投稿が公開ページの記事詳細で見えない場合（不存在・非公開・スコープが公開状態でない・"
                    + "titleHidden で未課金・個人記事）は不存在と同一の 404（PUBLIC_008）。"
                    + " 未ログインの場合は 401。応答に作者のユーザー ID は含めず、mine=true を返す。")
    public ResponseEntity<PublicPostCommentResponse> postComment(
            @PathVariable Long postId,
            @RequestBody @Valid PublicPostCommentRequest request,
            Authentication authentication) {
        Long authorId = SecurityUtils.getCurrentUserId();
        // titleHidden の有料ゲートは投稿者自身の課金状態で判定する
        assertCommentTarget(postId, authorId);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(commentService.postComment(postId, authorId, request));
    }

    /**
     * コメントを論理削除する（投稿者本人または ADMIN のみ）。
     *
     * <p>認証は Spring Security のデフォルト挙動（未認証時は 401）に委ねる。
     * 権限チェック（本人 or ADMIN）はサービス層で実施する。</p>
     *
     * @param postId         対象 BlogPost の ID（URL の一貫性のために含めるが、サービス層では未使用）
     * @param commentId      削除対象コメントの UUID
     * @param authentication Spring Security の認証情報
     * @return 204 No Content
     *
     * <p><b>認可方式（{@link AuthorizedInService} メソッド付与）</b>:
     * {@code PublicPostCommentService#deleteComment} が commentId から取得したコメントの
     * {@code authorId} と操作者を比較し（{@code isAdmin} なら例外）、不一致なら 403 を投げる。
     * 認可根治戦役 Wave6 監査済。</p>
     */
    @AuthorizedInService
    @DeleteMapping("/{commentId}")
    @Operation(
            summary = "公開投稿コメント削除（ログイン必須）",
            description = "投稿者本人または ADMIN（hasRole('ADMIN') or hasRole('SYSTEM_ADMIN')）のみ実行可能。"
                    + " コメントが存在しない場合は 404（PUBLIC_009）。"
                    + " 権限がない場合は 403（PUBLIC_010）。"
                    + " 未ログインの場合は 401。")
    public ResponseEntity<Void> deleteComment(
            @PathVariable Long postId,
            @PathVariable UUID commentId,
            Authentication authentication) {
        Long requestUserId = SecurityUtils.getCurrentUserId();
        boolean isAdmin = isAdminOrSystemAdmin(authentication);
        commentService.deleteComment(commentId, requestUserId, isAdmin);
        return ResponseEntity.noContent().build();
    }

    /**
     * 記事がコメント対象（公開ページの記事詳細で見える記事）でなければ、不存在 ID と同一の
     * {@link PublicViewErrorCode#PUBLIC_008}（404）を投げる。
     *
     * @param postId       対象 BlogPost の ID
     * @param viewerUserId 閲覧者 ID（未ログインは null）
     */
    private void assertCommentTarget(Long postId, Long viewerUserId) {
        if (!blogPostIdReadGate.isPublicCommentTarget(postId, viewerUserId)) {
            throw new BusinessException(PublicViewErrorCode.PUBLIC_008);
        }
    }

    /**
     * 認証情報から ADMIN または SYSTEM_ADMIN ロールを保持しているか判定する。
     *
     * @param authentication Spring Security の認証情報
     * @return ADMIN / SYSTEM_ADMIN の場合 true
     */
    private boolean isAdminOrSystemAdmin(Authentication authentication) {
        if (authentication == null) {
            return false;
        }
        return authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(a -> a.equals("ROLE_ADMIN") || a.equals("ROLE_SYSTEM_ADMIN"));
    }
}
