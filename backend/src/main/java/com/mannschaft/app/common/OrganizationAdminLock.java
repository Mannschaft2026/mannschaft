package com.mannschaft.app.common;

/** 決済と組織管理権限の失効を同じ行ロックで直列化する。 */
public interface OrganizationAdminLock {

    /** 呼出元のトランザクション内で現役利用者と組織 ADMIN の割当をロックし、権限を判定する。 */
    boolean lockOrganizationAdmin(Long userId, Long organizationId);
}
