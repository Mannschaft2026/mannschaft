package com.mannschaft.app.advertising.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * 広告配信の年齢判定の窓口（CMP-261216-1823）。
 *
 * <p>18歳未満の利用者と、年齢を確定できない利用者（{@code users.birth_year} が NULL、または
 * {@code users.birth_date} が無い・解析できない）を、ターゲティング広告の配信対象から必ず外す
 * （マスター裁可: 年齢不明は fail-closed で外す）。メッセージ型（F09.17）・運用型（F09.19）・
 * プロモーション（F09.2）の配信経路は、本クラスを通して配信可否を決める（番人
 * {@code AdAgeEligibilityGateArchTest}）。</p>
 *
 * <p>年齢判定は {@code AgeGroupCalculator#isMinorInUserZone}（利用者 TZ の暦日）を唯一の算出元とし、
 * 本クラスで二重実装しない。取得は {@code ParentalConsentReleaseBatchService} と同じ二段構え
 * （{@code birth_year} での粗い絞り込み → 境界年のみ復号して確定）で、chunk 単位に行う
 * （対象者数に比例してクエリ数が増えないこと）。</p>
 *
 * <p><b>試練時点の骨格</b>: 本体ロジックは未実装。入力をそのまま返す／{@code true} を返すため、
 * 受け入れテストは red になる。実装は出陣で行う。</p>
 */
@Service
@RequiredArgsConstructor
public class AdAgeEligibilityService {

    /** 現在時刻（{@code ClockConfig#utcClock}）。暦日は利用者ごとの {@code users.timezone} で決める。 */
    private final Clock clock;

    /**
     * 配信してよい（18歳以上と確定した）利用者 ID だけを返す。
     *
     * @param userIds 候補の利用者 ID（null・空可）
     * @return 配信してよい利用者 ID
     */
    public Set<Long> filterEligible(Collection<Long> userIds) {
        return filterEligibleAt(userIds, clock.instant());
    }

    /**
     * 指定時刻を基準に、配信してよい（18歳以上と確定した）利用者 ID だけを返す。
     *
     * @param userIds 候補の利用者 ID（null・空可）
     * @param now     判定時刻
     * @return 配信してよい利用者 ID
     */
    public Set<Long> filterEligibleAt(Collection<Long> userIds, Instant now) {
        // TODO(CMP-261216-1823 出陣): 二段構えの年齢判定を実装する。骨格は入力をそのまま返す。
        Set<Long> result = new LinkedHashSet<>();
        if (userIds == null) {
            return result;
        }
        userIds.stream().filter(Objects::nonNull).forEach(result::add);
        return result;
    }

    /**
     * 1人の利用者に配信してよいか（18歳以上と確定したか）を返す。
     *
     * @param userId 利用者 ID
     * @return 配信してよいなら true
     */
    public boolean isEligible(Long userId) {
        return isEligibleAt(userId, clock.instant());
    }

    /**
     * 指定時刻を基準に、1人の利用者に配信してよいかを返す。
     *
     * @param userId 利用者 ID
     * @param now    判定時刻
     * @return 配信してよいなら true
     */
    public boolean isEligibleAt(Long userId, Instant now) {
        // TODO(CMP-261216-1823 出陣): 年齢判定を実装する。骨格は常に true を返す。
        return true;
    }
}
