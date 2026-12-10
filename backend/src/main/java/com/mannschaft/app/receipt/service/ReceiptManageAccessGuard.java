package com.mannschaft.app.receipt.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.receipt.ReceiptScopeType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 領収書の管理経路の認可（CMP-261208-1107。マスター裁定「領収書を確認できるのは、管理者と、権限を委譲された副管理者のみ」）。
 *
 * <p>領収書の管理経路（一覧・詳細・PDF・CSV・ZIP・但し書き候補・発行待ちキュー・発行・一括発行・プレビュー・
 * 再発行プレビュー・承認・メール送信）は、スコープ（TEAM / ORGANIZATION）の <b>ADMIN</b>、または権限グループで
 * {@link #RECEIPT_MANAGE} を委譲された <b>DEPUTY_ADMIN</b> だけに許す。判定は
 * {@link AccessControlService#hasAdminOrPermissionInScope} / {@link AccessControlService#checkAdminOrHasPermissionInScope}
 * に一本化する（SYSTEM_ADMIN 単独・MEMBER〔MEMBER 向けグループで権限を持っていても〕・SUPPORTER・非所属は 403 COMMON_002）。
 * {@code PLATFORM} はテナント API では扱えないため判定へ回さず 403 にする。</p>
 *
 * <p>対象外: 無効化・一括無効化（ADMIN 限定化は PR #3605 の担当）、発行者設定・ロゴ・プリセット、運営の
 * {@code PlatformReceiptService}。</p>
 *
 * <p>{@code @Transactional} を付けない入口専用コンポーネント（{@code ParkingApplicationAccessPolicy} と同型）。
 * {@code ReceiptService} はコンストラクタが ArchUnit 凍結ストアのキーに含まれ注入を増やせないため、
 * 同じ判定を静的版 {@link #requireManage(AccessControlService, Long, ReceiptScopeType, Long)} で呼ぶ。</p>
 */
@Component
@RequiredArgsConstructor
public class ReceiptManageAccessGuard {

    /** 領収書の管理権限（V291 で登録。ADMIN に既定付与・DEPUTY_ADMIN は権限グループで手動付与）。 */
    public static final String RECEIPT_MANAGE = "RECEIPT_MANAGE";

    private final AccessControlService accessControlService;

    /** 領収書を管理できるか（ADMIN、または RECEIPT_MANAGE を持つ DEPUTY_ADMIN）。 */
    public boolean canManage(Long userId, ReceiptScopeType scopeType, Long scopeId) {
        if (!isTenantScope(scopeType)) {
            return false;
        }
        return accessControlService.hasAdminOrPermissionInScope(userId, scopeId, scopeType.name(), RECEIPT_MANAGE);
    }

    /**
     * 領収書の管理権限を要求する。なければ 403（COMMON_002）。
     * 対象の領収書を引く前に呼ぶこと（権限のない者に存在の有無を漏らさない）。
     */
    public void requireManage(Long userId, ReceiptScopeType scopeType, Long scopeId) {
        requireManage(accessControlService, userId, scopeType, scopeId);
    }

    /**
     * {@link #requireManage(Long, ReceiptScopeType, Long)} の静的版（{@code ReceiptService} 用）。
     * 判定は同一。
     */
    public static void requireManage(AccessControlService accessControlService, Long userId,
                                     ReceiptScopeType scopeType, Long scopeId) {
        if (!isTenantScope(scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        accessControlService.checkAdminOrHasPermissionInScope(userId, scopeId, scopeType.name(), RECEIPT_MANAGE);
    }

    private static boolean isTenantScope(ReceiptScopeType scopeType) {
        return scopeType == ReceiptScopeType.TEAM || scopeType == ReceiptScopeType.ORGANIZATION;
    }
}
