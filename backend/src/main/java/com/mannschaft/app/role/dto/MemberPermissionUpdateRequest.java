package com.mannschaft.app.role.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * MEMBER 既定権限の完全指定の要求。範囲外機能の閉鎖中は 2 件（{@code MANAGE_SCHEDULES}・{@code MANAGE_POSTS}）、
 * 開放中は 3 件（{@code MANAGE_FILES} を加える）を完全に指定する（陣 A4-7 T3a。件数の照合は Service が開閉で行う）。
 */
public record MemberPermissionUpdateRequest(
        @NotNull @Size(min = 2, max = 3) List<@Valid MemberPermissionUpdateItem> permissions) {
}
