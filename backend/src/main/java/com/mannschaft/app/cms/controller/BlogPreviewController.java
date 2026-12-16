package com.mannschaft.app.cms.controller;

import com.mannschaft.app.cms.dto.BlogPreviewResponse;
import com.mannschaft.app.cms.service.BlogPreviewQueryService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.IntentionallyPublic;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * ブログ記事プレビュー閲覧 Controller（CMP-261202-1736。ログイン不要）。
 *
 * <p>発行は {@code POST /api/v1/blog/posts/{id}/preview-token}（書込の門）。本クラスは、発行されたリンクを
 * 受け取った外部レビュワーが下書きを読むための窓口で、{@code SecurityConfig} が本パスに限って
 * {@code permitAll} とする。レート制限は {@code PublicApiRateLimitFilter} の公開区画（トークン総当りの抑止）。</p>
 *
 * <p>応答（404 を含む）には必ず {@code Cache-Control: no-store}・{@code Referrer-Policy: no-referrer}・
 * {@code X-Robots-Tag: noindex} を付ける。トークンが URL に載るため、キャッシュ・Referer 漏れ・検索エンジンへの
 * 登録を防ぐ。</p>
 */
@RestController
@RequestMapping("/api/v1/public/blog-posts/preview")
@Tag(name = "ブログ プレビュー閲覧 API（ログイン不要）")
@RequiredArgsConstructor
public class BlogPreviewController {

    private final BlogPreviewQueryService previewQueryService;

    /**
     * プレビュートークンで下書きの内容を取得する。
     *
     * <p><b>公開根拠（{@link IntentionallyPublic} メソッド付与）</b>:
     * {@code SecurityConfig} の {@code requestMatchers(GET, "/api/v1/public/blog-posts/preview/*").permitAll()}。</p>
     *
     * <p><b>公開してよいと判断した理由</b>:
     * 外部レビュワー（アカウントを持たない人）が下書きを確認できるようにするという要件（マスター裁可済み）。
     * トークン（256 ビットの乱数。DB にはハッシュだけを保存）を知っていること自体が認可の根拠で、
     * 期限（24 時間）・状態（DRAFT/PENDING_REVIEW）・論理削除・スコープの状態を満たさないものは
     * 理由を区別せず一律 404 CMS_001 にする。応答は公開用 DTO のみで、作者の内部 ID 等は返さない。</p>
     *
     * @param token    平文トークン（base64url・43 文字）。ログに出さない
     * @param response ヘッダ付与用（エラー応答にも効かせるため先に設定する）
     */
    @IntentionallyPublic("/api/v1/public/blog-posts/preview/*")
    @GetMapping("/{token}")
    @Operation(summary = "ブログ記事プレビュー取得（ログイン不要）",
            description = "プレビュートークンを知る者だけが下書きを読める。無効・期限切れ・公開済み・削除済みはすべて 404 CMS_001。")
    public ResponseEntity<ApiResponse<BlogPreviewResponse>> getBlogPostPreview(
            @PathVariable String token, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("X-Robots-Tag", "noindex, nofollow");
        // 所属チームが非公開なら正式メンバー以上でログインしている閲覧者だけに見せる（CMP-261124-0159 PR-Z。未ログインは null）
        return ResponseEntity.ok(ApiResponse.of(previewQueryService.getPreview(token, SecurityUtils.getCurrentUserIdOrNull())));
    }
}
