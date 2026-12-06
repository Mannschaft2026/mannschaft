package com.mannschaft.app.social.repository;

import com.mannschaft.app.social.entity.TeamFriendPairStateEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;
import java.util.UUID;

public interface TeamFriendPairStateRepository extends JpaRepository<TeamFriendPairStateEntity, UUID> {

    Optional<TeamFriendPairStateEntity> findByTeamAIdAndTeamBId(long teamAId, long teamBId);

    @Query(value = "SELECT * FROM team_friend_pair_states WHERE id = UUID_TO_BIN(:id) FOR UPDATE NOWAIT", nativeQuery = true)
    Optional<TeamFriendPairStateEntity> lockPair(String id);
}
