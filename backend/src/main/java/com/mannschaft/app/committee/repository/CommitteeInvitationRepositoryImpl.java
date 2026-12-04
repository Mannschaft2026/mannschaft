package com.mannschaft.app.committee.repository;

import com.mannschaft.app.committee.entity.CommitteeInvitationEntity;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

/** Spring Data fragment。ロック前に読んだ招集状を永続化コンテキストから外すことだけを担う。 */
@Repository
@RequiredArgsConstructor
class CommitteeInvitationRepositoryImpl implements CommitteeInvitationRepositoryCustom {

    private final EntityManager entityManager;

    @Override
    public void detachBeforeLockedRead(CommitteeInvitationEntity invitation) {
        entityManager.detach(invitation);
    }
}
