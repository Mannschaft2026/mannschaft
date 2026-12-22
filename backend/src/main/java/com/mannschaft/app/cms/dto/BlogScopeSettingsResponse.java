package com.mannschaft.app.cms.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * チーム／組織のブログ設定の応答（CMP-261207-0833）。
 *
 * <p>{@code version} は次の更新で送り返す楽観的ロックの値。設定の行がまだ無いスコープ（既定値のまま）は 0。</p>
 */
@Getter
@RequiredArgsConstructor
public class BlogScopeSettingsResponse {

    /** TRUE = 掲載申請を承認不要で即掲載する。 */
    private final Boolean publicationAutoApprove;
    private final Integer version;
}
