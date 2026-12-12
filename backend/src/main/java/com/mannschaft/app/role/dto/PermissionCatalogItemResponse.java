package com.mannschaft.app.role.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.List;

/**
 * 権限カタログの 1 件（{@code GET /api/v1/permissions}）。権限グループの作成・更新で選ぶ権限の一覧に使う。
 */
@Getter
@RequiredArgsConstructor
@Schema(name = "PermissionCatalogItemResponse")
public class PermissionCatalogItemResponse {

    /** 権限 ID（権限グループの作成・更新リクエストの {@code permissionIds} に渡す値）。 */
    private final Long id;

    /** 権限名（コード。例: {@code MANAGE_ORG_AFFILIATION}）。 */
    private final String name;

    /** 表示名。 */
    private final String displayName;

    /** 権限の対象スコープ（{@code TEAM} / {@code ORGANIZATION}）。 */
    private final String scope;

    /**
     * 委譲権限か（DEPUTY_ADMIN の既定付与に無い権限。DelegatedPermissionPolicy）。CMP-261211-1354 以降、権限グループの操作は
     * 権限名を問わずスコープの ADMIN だけなので、これは「副管理者がもともと持たない権限か」の表示用（名前は互換のため維持）。
     */
    private final boolean adminOnlyGrantable;

    /**
     * この権限を含められる権限グループの対象ロール（{@code DEPUTY_ADMIN} / {@code MEMBER}）。
     * 課金権限は DEPUTY_ADMIN のみ。作成・更新 API はこれに反する組合せを 400 で拒否する。
     */
    private final List<String> assignableTargetRoles;
}
