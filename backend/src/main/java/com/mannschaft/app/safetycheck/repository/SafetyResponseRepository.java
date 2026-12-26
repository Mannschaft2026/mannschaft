package com.mannschaft.app.safetycheck.repository;

import com.mannschaft.app.safetycheck.SafetyResponseStatus;
import com.mannschaft.app.safetycheck.entity.SafetyResponseEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 安否確認回答リポジトリ。
 */
public interface SafetyResponseRepository extends JpaRepository<SafetyResponseEntity, Long> {

    /**
     * 安否確認IDに紐づく全回答を取得する。
     */
    List<SafetyResponseEntity> findBySafetyCheckIdOrderByRespondedAtAsc(Long safetyCheckId);

    /**
     * 安否確認IDとユーザーIDで回答を取得する。
     */
    Optional<SafetyResponseEntity> findBySafetyCheckIdAndUserId(Long safetyCheckId, Long userId);

    /**
     * 安否確認IDに紐づく回答数を取得する。
     */
    long countBySafetyCheckId(Long safetyCheckId);

    /** 安否確認ごとの回答数。 */
    interface RespondedCount {
        Long getSafetyCheckId();

        Long getRespondedCount();
    }

    /**
     * 複数の安否確認の回答数を1回の照会で取得する。回答が無い安否確認は結果に含まれない。
     */
    @Query("SELECT sr.safetyCheckId AS safetyCheckId, COUNT(sr) AS respondedCount FROM SafetyResponseEntity sr "
            + "WHERE sr.safetyCheckId IN :safetyCheckIds GROUP BY sr.safetyCheckId")
    List<RespondedCount> countBySafetyCheckIds(@Param("safetyCheckIds") Collection<Long> safetyCheckIds);

    /**
     * 複数の安否確認に対する、1人のユーザーの回答を1回の照会で取得する。
     */
    List<SafetyResponseEntity> findBySafetyCheckIdInAndUserId(Collection<Long> safetyCheckIds, Long userId);

    /**
     * 安否確認IDに紐づく回答済みユーザーIDリストを取得する。
     */
    @Query("SELECT sr.userId FROM SafetyResponseEntity sr WHERE sr.safetyCheckId = :safetyCheckId")
    List<Long> findRespondedUserIdsBySafetyCheckId(@Param("safetyCheckId") Long safetyCheckId);

    /**
     * 安否確認IDとステータスで回答一覧を取得する。
     */
    List<SafetyResponseEntity> findBySafetyCheckIdAndStatusOrderByRespondedAtAsc(
            Long safetyCheckId, SafetyResponseStatus status);
}
