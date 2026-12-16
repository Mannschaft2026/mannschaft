package com.mannschaft.app.role.service;

import com.mannschaft.app.role.security.BillingPermissionGroupGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collection;

/**
 * 管理画面 API（{@code AdminPermissionGroupController}）の入口で、スコープ管理権限の確認（スコープ ADMIN 本人限定。
 * CMP-261211-1354）が権限グループの作成・割当・解除を拒否したとき、課金権限を含む要求なら拒否監査を残す（F20.1 §2）。
 * 更新・削除・複製は入口で拒否せずサービス内で課金ガードを先に通すため、ここを使わない。
 *
 * <p>判定は {@link BillingPermissionGroupGuard#recordAssignmentDenied} に委ね、指定されたグループ ID だけを使う。
 * 対象ユーザーの存在・所属・既存割当は読まない。</p>
 *
 * <p>{@code @Transactional} を付けない独立した入口にしている。{@link PermissionGroupService} はクラス全体が
 * {@code @Transactional} のため、そこに置くと拒否監査（auth ドメインの監査ログ）へ届く新しいトランザクション入口になり、
 * D-3T（トランザクションをドメイン内に閉じる）に反する。監査の記録自体は {@code AuditLogService} が非同期・
 * 独立トランザクションで行うため、ここでトランザクションを張る必要はない。</p>
 */
@Service
@RequiredArgsConstructor
public class PermissionGroupAssignmentDenialRecorder {

    private final BillingPermissionGroupGuard billingPermissionGroupGuard;

    /**
     * @param removedGroupIds   解除を指定したグループ ID
     * @param requestedGroupIds 割当を指定したグループ ID
     */
    public void recordAssignmentDenied(
            Long actorUserId,
            Long recipientUserId,
            Long scopeId,
            String scopeType,
            Collection<Long> removedGroupIds,
            Collection<Long> requestedGroupIds) {
        billingPermissionGroupGuard.recordAssignmentDenied(
                actorUserId, recipientUserId, scopeId, scopeType, removedGroupIds, requestedGroupIds);
    }

    /**
     * 作成の入口拒否。要求された権限 ID が課金キーを含めば CREATE の拒否監査を残す。
     */
    public void recordCreateDenied(
            Long actorUserId,
            Long scopeId,
            String scopeType,
            Collection<Long> requestedPermissionIds) {
        billingPermissionGroupGuard.recordCreateDenied(actorUserId, scopeId, scopeType, requestedPermissionIds);
    }
}
