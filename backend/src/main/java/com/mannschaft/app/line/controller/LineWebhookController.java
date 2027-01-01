package com.mannschaft.app.line.controller;

import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.line.service.LineWebhookService;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * LINE Webhook受信コントローラー（認証不要）。
 *
 * <p><b>認可根拠（{@link AuthorizedInService} クラス付与・全 1 EP が該当）</b>:
 * {@link #receiveWebhook} は {@link LineWebhookService#handleWebhook} で、channel secret による
 * HMAC-SHA256 署名（{@code X-Line-Signature}）を受信した生のバイト列から計算し、<b>定数時間比較</b>する。
 * 検証は常に行い、正しくなければ 400（LINE_003）で拒否して副作用を残さない。
 * 認可根治戦役 Wave5 監査済。</p>
 */
@AuthorizedInService
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/line/webhook")
@RequiredArgsConstructor
public class LineWebhookController {

    private final LineWebhookService lineWebhookService;

    /**
     * LINE Webhookイベントを受信する。
     *
     * <p>署名の不一致・ヘッダの欠落・署名を計算できない場合・設定の不在は、どれも同じ 400（LINE_003）を返す。
     * 無効な設定は、署名が正しければ 200 を返して何も処理しない。</p>
     *
     * <p>本文は {@code byte[]} で受ける。文字列で受けると Content-Type の charset で変換され、
     * LINE が署名したバイト列と一致しなくなるため。OpenAPI では {@code byte[]} が Base64 文字列と
     * 表されるので、実際に送られる JSON の文字列として宣言する。</p>
     */
    @AlwaysReachable(category = AlwaysReachableCategory.PLATFORM_INFRA,
            reason = "LINEからの外部通知をGate状態にかかわらず受領するため")
    @PostMapping("/{webhookSecret}")
    @ResponseStatus(HttpStatus.OK)
    @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                    schema = @Schema(implementation = String.class)))
    public void receiveWebhook(
            @PathVariable String webhookSecret,
            @RequestHeader(value = "X-Line-Signature", required = false) String signature,
            @RequestBody byte[] requestBody) {
        lineWebhookService.handleWebhook(webhookSecret, signature, requestBody);
    }
}
