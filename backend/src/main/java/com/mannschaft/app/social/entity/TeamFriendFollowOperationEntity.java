package com.mannschaft.app.social.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/** 発行済み操作を主体・方向・世代に束縛する。 */
@Entity
@Table(name = "team_friend_follow_operations", indexes =
        @Index(name = "idx_team_friend_follow_operation_expiry", columnList = "expires_at, id"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class TeamFriendFollowOperationEntity extends UuidV7Entity {

    @Column(name = "pair_state_id", nullable = false)
    private UUID pairStateId;
    @Column(name = "actor_user_id", nullable = false)
    private long actorUserId;
    @Column(name = "a_to_b", nullable = false)
    private boolean aToB;
    @Column(name = "cancel_generation", nullable = false)
    private long cancelGeneration;
    @Column(name = "applied_follow_id")
    private Long appliedFollowId;
    @Column(name = "created_follow", nullable = false)
    private boolean createdFollow;
    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public TeamFriendFollowOperationEntity(TeamFriendPairStateEntity pair, long actorUserId,
                                           boolean aToB, Instant now, Instant expiresAt) {
        this.pairStateId = pair.getId();
        this.actorUserId = actorUserId;
        this.aToB = aToB;
        this.cancelGeneration = pair.generation(aToB);
        this.createdAt = now;
        this.updatedAt = now;
        this.expiresAt = expiresAt;
    }

    public void apply(long followId, boolean created, Instant now) {
        appliedFollowId = followId;
        createdFollow = created;
        updatedAt = now;
    }
}
