package com.mannschaft.app.committee.repository;

import com.mannschaft.app.committee.entity.CommitteeMemberEntity;
import com.mannschaft.app.committee.entity.CommitteeRole;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 委員会メンバーリポジトリ。
 */
public interface CommitteeMemberRepository extends JpaRepository<CommitteeMemberEntity, Long> {

    /**
     * 現役メンバーであるか確認する。
     */
    boolean existsByCommitteeIdAndUserIdAndLeftAtIsNull(Long committeeId, Long userId);

    /**
     * 現役メンバー一覧を取得する。
     */
    List<CommitteeMemberEntity> findByCommitteeIdAndLeftAtIsNull(Long committeeId);

    /**
     * 現役の指定ロールのメンバー数をカウントする。
     */
    long countByCommitteeIdAndRoleAndLeftAtIsNull(Long committeeId, CommitteeRole role);

    /**
     * ユーザーの現役メンバーシップを取得する。
     */
    Optional<CommitteeMemberEntity> findByCommitteeIdAndUserIdAndLeftAtIsNull(Long committeeId, Long userId);

    /**
     * ユーザーが現役として所属する委員会のID一覧を取得する。
     */
    @Query("SELECT m.committeeId FROM CommitteeMemberEntity m WHERE m.userId = :userId AND m.leftAt IS NULL")
    List<Long> findActiveCommitteeIdsByUserId(@Param("userId") Long userId);

    /**
     * ユーザーの現役メンバーシップを、複数の委員会についてまとめて取得する（一覧の N+1 回避用）。
     */
    List<CommitteeMemberEntity> findByUserIdAndCommitteeIdInAndLeftAtIsNull(
            Long userId, Collection<Long> committeeIds);

    /**
     * 複数の委員会の現役メンバー数を、委員会 ID ごとにまとめて取得する（一覧の N+1 回避用）。
     * 各要素は {@code [committeeId(Long), count(Long)]}。現役メンバーがいない委員会は含まれない。
     */
    @Query("SELECT m.committeeId, COUNT(m) FROM CommitteeMemberEntity m "
            + "WHERE m.committeeId IN :committeeIds AND m.leftAt IS NULL GROUP BY m.committeeId")
    List<Object[]> countActiveMembersByCommitteeIds(@Param("committeeIds") Collection<Long> committeeIds);

    /**
     * 委員会の全現役メンバーを参加日時・ID順に悲観ロックして取得する。
     *
     * <p>後継委員長の選定中に、離脱・役職変更・加入が割り込んで無委員長または複数昇格に
     * ならないよう、候補集合そのものを固定する。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<CommitteeMemberEntity> findByCommitteeIdAndLeftAtIsNullOrderByJoinedAtAscIdAsc(Long committeeId);
}
