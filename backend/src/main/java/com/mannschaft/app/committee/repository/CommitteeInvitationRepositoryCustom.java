package com.mannschaft.app.committee.repository;

import com.mannschaft.app.committee.entity.CommitteeInvitationEntity;

/** 招集状の永続化コンテキスト操作（Spring Data fragment）。 */
public interface CommitteeInvitationRepositoryCustom {

    /**
     * ロック前に読んだ招集状を永続化コンテキストから外す。
     *
     * <p>同じ招集状が管理下に残っていると、後続の {@link CommitteeInvitationRepository#findByIdForUpdate} は
     * 行ロック（SELECT ... FOR UPDATE）を取っても既存インスタンスを返し、DB の最新値で上書きしない。
     * ロック待ちの間に commit された取り下げ・失効を見落として受諾で上書きしてしまうため、
     * ロック前の読み取りを外してから、ロック付きで読み直す（CMP-261125-2349）。</p>
     */
    void detachBeforeLockedRead(CommitteeInvitationEntity invitation);
}
