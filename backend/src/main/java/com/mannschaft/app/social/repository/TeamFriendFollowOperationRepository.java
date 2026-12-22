package com.mannschaft.app.social.repository;

import com.mannschaft.app.social.entity.TeamFriendFollowOperationEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;
import java.util.UUID;

public interface TeamFriendFollowOperationRepository extends JpaRepository<TeamFriendFollowOperationEntity, UUID> {

    @Query(value = "SELECT * FROM team_friend_follow_operations WHERE id = UUID_TO_BIN(:id) AND expires_at > UTC_TIMESTAMP(6)",
            nativeQuery = true)
    Optional<TeamFriendFollowOperationEntity> findUnexpired(String id);

    @Query(value = """
            SELECT * FROM team_friend_follow_operations
             WHERE id = UUID_TO_BIN(:id) AND expires_at > UTC_TIMESTAMP(6)
             FOR UPDATE
            """, nativeQuery = true)
    Optional<TeamFriendFollowOperationEntity> lockUnexpired(String id);

    @Modifying
    @Query(value = """
            DELETE FROM team_friend_follow_operations
             WHERE expires_at <= UTC_TIMESTAMP(6) - INTERVAL 24 HOUR
             ORDER BY expires_at, id LIMIT 1000
            """, nativeQuery = true)
    int purgeExpiredBatch();
}
