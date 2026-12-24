package com.mannschaft.app.role.dto;

import lombok.Getter;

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
public class PermissionGroupResponse {

    private final Long id;
    private final String name;
    private final String targetRole;
    private final List<String> permissions;
    private final LocalDateTime createdAt;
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
        this(id, name, targetRole, permissions, createdAt, false, List.of());
    }

    public PermissionGroupResponse(Long id, String name, String targetRole, List<String> permissions,
                                   LocalDateTime createdAt, boolean restrictedByExtendedScope,
                                   List<String> retainedByExtendedScope) {
        this.id = id;
        this.name = name;
        this.targetRole = targetRole;
        this.permissions = permissions;
        this.createdAt = createdAt;
        this.restrictedByExtendedScope = restrictedByExtendedScope;
        this.retainedByExtendedScope = retainedByExtendedScope;
    }
}
