package com.mannschaft.app.role.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 権限グループレスポンス。
 *
 * <p>CMP-261211-1354: 旧 {@code containsAdminOnlyPermission}（ADMIN 専用権限を含むか）は撤去した。権限グループの操作
 * （作成・更新・複製・削除・割当）は権限名を問わずスコープの ADMIN 本人だけで、割当を持つメンバーのロール変更・除名・
 * ブロックの可否も割当の有無で決まる（権限の中身に依存しない。マスター裁定 2026-12-15）ため、グループ単位の印は不要。</p>
 */
@Getter
@RequiredArgsConstructor
public class PermissionGroupResponse {

    private final Long id;
    private final String name;
    private final String targetRole;
    private final List<String> permissions;
    private final LocalDateTime createdAt;
}
