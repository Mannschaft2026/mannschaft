package com.mannschaft.app.admin.controller;

import com.mannschaft.app.admin.dto.PublicFeatureFlagResponse;
import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.common.security.IntentionallyPublic;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 匿名で読める公開フラグ API（先行リリース 陣 A4-1）。
 *
 * <p>範囲外ページを FE でルートごと閉じるため、未ログイン（SSR を含む）でも閉鎖キーの開閉を知る必要がある。
 * 認証必須の {@link FeatureFlagController}（{@code GET /api/v1/feature-flags}）は未ログインでは使えないので、
 * 匿名許可リスト（{@link #ANONYMOUS_FLAG_KEYS}）に載せたキーだけを返す専用の入口を置く。</p>
 *
 * <p><b>公開してよい理由</b>: 返すのは「範囲外機能が開いているか」の真偽 1 件だけで、個人データ・テナント固有データ・
 * 管理者専用情報（description / updatedBy / id）を含まない。他のフラグ（機能別キー等）は許可リスト外のため一切返さない
 * （{@code findAll} は使わない）。行が無い場合も {@code enabled:false}（フェイルクローズ）。
 * 許可リストへキーを足すときは、キーの開閉が匿名に漏れて良いことを必ず確認すること。</p>
 *
 * <p>レート制限はかけない（キャッシュ済みの極小の読み取りで、SSR が同一 IP から毎リクエスト呼ぶため
 * IP 単位の制限は誤って SSR を絞る）。{@code Cache-Control: no-cache} で、管理 API での切替を直後に反映させる。</p>
 */
@IntentionallyPublic("/api/v1/public/feature-flags")
@RestController
@RequestMapping("/api/v1/public/feature-flags")
@Tag(name = "フィーチャーフラグ（匿名公開）", description = "未ログインでも読める公開フラグ（許可リストのキーのみ）")
@RequiredArgsConstructor
public class PublicFeatureFlagController {

    /** 匿名に開閉を公開してよいフラグキー（初期値は範囲外機能の閉鎖キー 1 件）。 */
    static final List<String> ANONYMOUS_FLAG_KEYS = List.of(ExtendedScopeGate.CLOSURE_KEY);

    private final FeatureFlagService featureFlagService;

    /**
     * 匿名許可リストのフラグの開閉を取得する。
     */
    @AlwaysReachable(category = AlwaysReachableCategory.GATE_CONTROL_PLANE,
            reason = "未ログインの FE が範囲外ページの閉鎖状態を取得し、閉鎖表示へ切り替えるため")
    @GetMapping
    @Operation(summary = "匿名公開フィーチャーフラグ取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<PublicFeatureFlagResponse>>> getAnonymousFlags() {
        List<PublicFeatureFlagResponse> flags = ANONYMOUS_FLAG_KEYS.stream()
                .map(key -> new PublicFeatureFlagResponse(key, featureFlagService.isEnabled(key)))
                .toList();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noCache())
                .body(ApiResponse.of(flags));
    }
}
