package com.mannschaft.app.incident;

/**
 * 1 件のインシデントに対して、操作者が担う役割。1 人が複数を兼ねることがある（例: 報告者兼管理者）。
 */
public enum IncidentActorRole {

    /** スコープの管理者（ADMIN / DEPUTY_ADMIN） */
    ADMIN,

    /** 担当者（USER としてアサインされた人。外部業者は含まない） */
    ASSIGNEE,

    /** 報告者本人 */
    REPORTER
}
