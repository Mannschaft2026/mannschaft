package com.mannschaft.app.role.dto;

import lombok.Getter;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 権限グループレスポンス。
 */
@Getter
public class PermissionGroupResponse {

    private final Long id;
    private final String name;
    private final String targetRole;
    private final List<String> permissions;
    private final LocalDateTime createdAt;
    /**
     * ADMIN 専用権限（MANAGE_ORG_AFFILIATION 等）を含むか。含むグループの更新・削除・割当は、
     * スコープ ADMIN 本人（SYSTEM_ADMIN 不可）だけができる。FE が操作の可否と理由の表示に使う。
     */
    private final boolean containsAdminOnlyPermission;
    /**
     * 範囲外機能の閉鎖中に、範囲外の権限を含むグループか（陣 A4-7 T3a）。true のグループは、閉鎖中は新しく割り当てられず
     * （既に付いている分は外せる）、対象ロールも変えられず、複製もできない。FE は割当ダイアログで新規の割当を止め、注記を出す。
     * 開放中は常に false。範囲内と範囲外の混在グループと範囲外だけのグループを区別しない（保存できるかの判定には使わない）。
     */
    private final boolean restrictedByExtendedScope;
    /**
     * 範囲外機能の閉鎖中に、このグループが保持している範囲外の権限名（陣 A4-7 T3a）。閉鎖中は更新の要求から外せない
     * （外すと 409 {@code ROLE_020}）。FE はこれらのチェックを解除できないようにし、理由を示す。開放中は常に空。
     */
    private final List<String> retainedByExtendedScope;

    public PermissionGroupResponse(Long id, String name, String targetRole, List<String> permissions,
                                   LocalDateTime createdAt) {
        this(id, name, targetRole, permissions, createdAt, false);
    }

    public PermissionGroupResponse(Long id, String name, String targetRole, List<String> permissions,
                                   LocalDateTime createdAt, boolean containsAdminOnlyPermission) {
        this(id, name, targetRole, permissions, createdAt, containsAdminOnlyPermission, false);
    }

    public PermissionGroupResponse(Long id, String name, String targetRole, List<String> permissions,
                                   LocalDateTime createdAt, boolean containsAdminOnlyPermission,
                                   boolean restrictedByExtendedScope) {
        this(id, name, targetRole, permissions, createdAt, containsAdminOnlyPermission, restrictedByExtendedScope,
                List.of());
    }

    public PermissionGroupResponse(Long id, String name, String targetRole, List<String> permissions,
                                   LocalDateTime createdAt, boolean containsAdminOnlyPermission,
                                   boolean restrictedByExtendedScope, List<String> retainedByExtendedScope) {
        this.id = id;
        this.name = name;
        this.targetRole = targetRole;
        this.permissions = permissions;
        this.createdAt = createdAt;
        this.containsAdminOnlyPermission = containsAdminOnlyPermission;
        this.restrictedByExtendedScope = restrictedByExtendedScope;
        this.retainedByExtendedScope = retainedByExtendedScope;
    }
}
