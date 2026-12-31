package com.mannschaft.app.team.repository;

import java.util.UUID;

/**
 * 「組織 ID・ACTIVE な加盟チーム ID・所属チームグループ ID」の軽量射影（CMP-261231-1620。複数組織の組織告知の宛先照合用）。
 * 同じチームが組織ごとに別のグループに属しうるため、組織 ID を必ず持つ。
 */
public interface OrgTeamGroupAssignmentProjection {

    /** 加盟先の組織 ID。 */
    Long getOrganizationId();

    /** チーム ID。 */
    Long getTeamId();

    /** 所属チームグループ ID（未分類は null。削除済みグループを指すこともある）。 */
    UUID getGroupId();
}
