package com.mannschaft.app.webhook.service;

/** Webhook・API キーの入力の上限。長さは DB の列（webhook_endpoints・incoming_webhook_tokens・api_keys）に合わせる。 */
final class WebhookInputLimits {

    static final int NAME_MAX = 100;

    static final int URL_MAX = 1000;

    /** 空白以外の文字を1つは含む。全角空白も空白とみなす（{@code @NotBlank} は全角空白を通すので使わない）。 */
    static final String NOT_BLANK = "(?sU).*\\S.*";

    private WebhookInputLimits() {
    }
}
