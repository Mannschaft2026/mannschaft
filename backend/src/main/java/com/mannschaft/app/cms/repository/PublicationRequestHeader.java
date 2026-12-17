package com.mannschaft.app.cms.repository;

import java.util.UUID;

/**
 * 掲載申請の見出し（ID・掲載元・掲載先・申請者）。行ロックを取る前の認可・ロック順の決定に使う
 * （エンティティを永続化コンテキストに載せないので、後のロック付き読み取りが必ず最新の行を読む）。
 *
 * @param id             申請 ID
 * @param sourcePostId   掲載元の個人記事
 * @param teamId         掲載先チーム（組織なら NULL）
 * @param organizationId 掲載先組織（チームなら NULL）
 * @param applicantId    申請者（強匿名化後は NULL）
 */
public record PublicationRequestHeader(UUID id, Long sourcePostId, Long teamId, Long organizationId,
                                       Long applicantId) {

    /** 掲載先がチームか。 */
    public boolean targetsTeam() {
        return teamId != null;
    }

    /** 掲載先のスコープ ID。 */
    public Long scopeId() {
        return teamId != null ? teamId : organizationId;
    }
}
