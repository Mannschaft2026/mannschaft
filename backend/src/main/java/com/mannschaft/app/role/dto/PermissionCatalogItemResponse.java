package com.mannschaft.app.role.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.List;

/**
 * 権限カタログの 1 件（{@code GET /api/v1/permissions}）。権限グループの作成・更新で選ぶ権限の一覧に使う。
 *
 * <p>CMP-261211-1354: 旧 {@code adminOnlyGrantable}（ADMIN だけがグループへ含められる権限か）は撤去した。権限グループの
 * 作成・更新は権限名を問わずスコープの ADMIN 本人だけなので、権限ごとの区別は無い（マスター裁定 2026-12-12・12-15）。</p>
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
     * この権限を含められる権限グループの対象ロール（{@code DEPUTY_ADMIN} / {@code MEMBER}）。
     * 課金権限は DEPUTY_ADMIN のみ。作成・更新 API はこれに反する組合せを 400 で拒否する。
     */
    private final List<String> assignableTargetRoles;
}
