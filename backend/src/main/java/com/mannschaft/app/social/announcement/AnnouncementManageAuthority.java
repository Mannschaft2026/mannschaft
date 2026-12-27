package com.mannschaft.app.social.announcement;

import com.mannschaft.app.common.ScopeContentAccessGate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * チーム・組織のお知らせを管理できるか（解除・ピン留め・他人の元コンテンツのお知らせ化）の判定（CMP-261224-0723）。
 *
 * <p>ADMIN、または権限グループで {@code MANAGE_CONTENT} を付与された DEPUTY_ADMIN（実効権限。F01.2）だけが管理できる。
 * DEPUTY_ADMIN 以上のロールと実効権限の両方を要る（MEMBER 向けグループで {@code MANAGE_CONTENT} を持つ MEMBER は不可）。
 * COMMITTEE スコープはここで扱わない（呼び出し側が委員会メンバーかどうかで判定する）。</p>
 *
 * <p>{@code @Transactional} を持たず、他ドメインへは門 {@link ScopeContentAccessGate} 経由で呼ぶ（D-3T）。
 * 著者本人かどうかの判定は呼び出し側の責務。</p>
 */
@Component
@RequiredArgsConstructor
public class AnnouncementManageAuthority {

    private static final String MANAGE_CONTENT = "MANAGE_CONTENT";

    private final ScopeContentAccessGate scopeContentAccessGate;

    /** 当該チーム・組織のお知らせを管理できるか。 */
    public boolean canManage(Long userId, AnnouncementScopeType scopeType, Long scopeId) {
        String type = scopeType.name();
        return scopeContentAccessGate.isScopeAdminOrAbove(userId, scopeId, type)
                && scopeContentAccessGate.hasScopeAdminOrEffectivePermission(userId, scopeId, type, MANAGE_CONTENT);
    }
}
