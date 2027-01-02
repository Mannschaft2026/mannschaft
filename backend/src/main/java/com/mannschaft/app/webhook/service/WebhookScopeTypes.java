package com.mannschaft.app.webhook.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;

/**
 * scopeType の値の検査。{@code TEAM} か {@code ORGANIZATION} に完全一致する値だけを扱う。
 *
 * <p>DB の照合は大文字小文字などを区別しないので、認可（Java の完全一致）と検索で判定がずれないよう、
 * どの入口も認可より前にここで確かめる。</p>
 */
final class WebhookScopeTypes {

    private WebhookScopeTypes() {
    }

    static boolean isExact(String scopeType) {
        return "TEAM".equals(scopeType) || "ORGANIZATION".equals(scopeType);
    }

    /** リクエストの値を確かめる。違えば COMMON_001（400）。 */
    static void requireValidInput(String scopeType) {
        if (!isExact(scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
    }

    /** 作成のリクエストの値を確かめる。scopeId の欠落も、権限なしではなく入力の誤り（COMMON_001）にする。 */
    static void requireValidInput(String scopeType, Long scopeId) {
        requireValidInput(scopeType);
        if (scopeId == null) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
    }

    /** 保存済みの行の値を確かめる。違えば、どのスコープの物か決められないので権限なし（COMMON_002・403）とする。 */
    static void requireValidStored(String scopeType) {
        if (!isExact(scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }
}
