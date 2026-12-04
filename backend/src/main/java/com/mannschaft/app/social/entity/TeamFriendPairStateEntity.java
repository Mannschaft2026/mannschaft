package com.mannschaft.app.social.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

/** 空のペアでも使える調停行と、方向ごとの取消世代。 */
@Entity
@Table(name = "team_friend_pair_states", uniqueConstraints =
        @UniqueConstraint(name = "uk_team_friend_pair_state", columnNames = {"team_a_id", "team_b_id"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class TeamFriendPairStateEntity extends UuidV7Entity {

    @Column(name = "team_a_id", nullable = false)
    private long teamAId;
    @Column(name = "team_b_id", nullable = false)
    private long teamBId;
    @Column(name = "a_to_b_generation", nullable = false)
    private long aToBGeneration;
    @Column(name = "b_to_a_generation", nullable = false)
    private long bToAGeneration;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public long generation(boolean aToB) {
        return aToB ? aToBGeneration : bToAGeneration;
    }

    /** ペアをロックして、保存済みフォローを削除した後に呼ぶ。 */
    public void advance(boolean aToB, Instant now) {
        if (aToB) {
            aToBGeneration++;
        } else {
            bToAGeneration++;
        }
        updatedAt = now;
    }
}
