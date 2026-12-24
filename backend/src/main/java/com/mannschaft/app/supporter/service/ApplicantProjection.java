package com.mannschaft.app.supporter.service;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 承認の対象になる申請の、スコープで絞った {@code (applicationId, userId)} の投影（CMP-261010-1128 §2.3）。
 *
 * <p>承認・一括承認の Controller が取引の外で 1 回だけ取り（{@link SupporterService#findApplicantProjection}）、その申請者の集合で
 * 運営アカウントを判定し、<b>同じ投影</b>を承認の Service に渡す。判定した申請者と処理する申請者が構成上一致するので、判定漏れの
 * {@code IllegalStateException}（500）が起きない。投影に無い要求 ID（投影の時点で不在・他スコープ）は、後から DB に現れていても
 * 承認の Service が 404 {@code SUPPORTER_003} にし、ロックも書き込みもしない。</p>
 *
 * <p>申請者は申請の作成後に変わらない。投影は申請の実体を永続化コンテキストへ載せないスカラーの読みで作る（承認の取引の中で
 * 古い実体が返るのを避ける。§2.3 手順 3）。</p>
 */
public final class ApplicantProjection {

    private final Map<Long, Long> userIdByApplicationId;

    private ApplicantProjection(Map<Long, Long> userIdByApplicationId) {
        this.userIdByApplicationId = userIdByApplicationId;
    }

    /**
     * 投影を作る。
     *
     * @param userIdByApplicationId 申請 ID → 申請者のユーザー ID（null のキー・値は持たない）
     * @return 投影（変更不可）
     */
    public static ApplicantProjection of(Map<Long, Long> userIdByApplicationId) {
        Objects.requireNonNull(userIdByApplicationId, "userIdByApplicationId must not be null");
        Map<Long, Long> copy = new LinkedHashMap<>();
        userIdByApplicationId.forEach((applicationId, userId) -> copy.put(
                Objects.requireNonNull(applicationId, "applicationId must not be null"),
                Objects.requireNonNull(userId, "userId must not be null")));
        return new ApplicantProjection(Collections.unmodifiableMap(copy));
    }

    /** 申請 ID が投影にあるか。 */
    public boolean contains(Long applicationId) {
        return applicationId != null && userIdByApplicationId.containsKey(applicationId);
    }

    /** 申請 ID の申請者（投影に無ければ空）。 */
    public Optional<Long> userIdOf(Long applicationId) {
        return applicationId == null ? Optional.empty() : Optional.ofNullable(userIdByApplicationId.get(applicationId));
    }

    /** 投影に含まれる申請者のユーザー ID（重複なし・昇順）。運営アカウントの判定対象。 */
    public List<Long> userIds() {
        return userIdByApplicationId.values().stream().distinct().sorted().toList();
    }

    @Override
    public String toString() {
        return "ApplicantProjection" + userIdByApplicationId;
    }
}
