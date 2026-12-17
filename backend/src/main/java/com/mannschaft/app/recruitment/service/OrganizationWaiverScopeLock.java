package com.mannschaft.app.recruitment.service;

public interface OrganizationWaiverScopeLock {

    /** 現在の閉鎖世代を返す。スコープが不在または削除済みの場合は null を返す。 */
    Long lockForWaiver(Long scopeId);
}
