package com.mannschaft.app.advertising.service;

import com.mannschaft.app.auth.service.UserAgeProfileQueryService;
import com.mannschaft.app.common.util.AgeGroupCalculator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 広告配信の年齢判定の窓口（CMP-261216-1823）。
 *
 * <p>18歳未満の利用者と、年齢を確定できない利用者（{@code users.birth_year} が NULL、または
 * {@code users.birth_date} が無い・復号できない・解析できない）を、ターゲティング広告の配信対象から必ず外す
 * （マスター裁可: 年齢不明は fail-closed で外す）。メッセージ型（F09.17）・運用型（F09.19）・
 * プロモーション（F09.2）の配信経路は、本クラスを通して配信可否を決める（番人
 * {@code AdAgeEligibilityGateArchTest}）。</p>
 *
 * <p>年齢判定は {@code AgeGroupCalculator#isMinorInUserZone}（利用者 TZ の暦日）を唯一の算出元とし、
 * 本クラスで二重実装しない。取得は二段構えで行う。平文の {@code birth_year} で明らかな未成年と
 * 年齢不明を除き、残りを {@code birth_date} の復号値で確定する。生年が十分古くても、
 * {@code birth_date} が無い・復号できない・解析できない利用者は年齢不明として外す
 * （復号は1件ずつ行うので、1人の失敗は他の利用者に影響しない）。取得は auth の
 * {@link UserAgeProfileQueryService} を通し、chunk 単位に行う。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdAgeEligibilityService {

    /** 現在時刻（{@code ClockConfig#utcClock}）。暦日は利用者ごとの {@code users.timezone} で決める。 */
    private final Clock clock;

    private final UserAgeProfileQueryService userAgeProfileQueryService;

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
        Set<Long> result = new LinkedHashSet<>();
        if (userIds == null) {
            return result;
        }
        List<Long> ids = userIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return result;
        }
        // 暦日は利用者ごとに違うので、最も暦日が進んだオフセットの今日で生年の上限を決め、成人を取りこぼさない。
        LocalDate latestToday = LocalDate.ofInstant(now, ZoneOffset.MAX);
        int maxBirthYear = AgeGroupCalculator.adultBirthDateThreshold(latestToday).getYear();

        Map<Long, UserAgeProfileQueryService.AgeProfile> profiles =
                userAgeProfileQueryService.findAgeProfiles(ids, maxBirthYear).stream()
                        .collect(Collectors.toMap(UserAgeProfileQueryService.AgeProfile::userId, Function.identity()));
        for (Long id : ids) {
            UserAgeProfileQueryService.AgeProfile profile = profiles.get(id);
            if (profile != null && isAdult(profile, now)) {
                result.add(id);
            }
        }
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
        return userId != null && !filterEligibleAt(List.of(userId), now).isEmpty();
    }

    /** 生年月日が解析でき、利用者 TZ の暦日で18歳以上なら true。解析できなければ年齢不明（false）。 */
    private boolean isAdult(UserAgeProfileQueryService.AgeProfile profile, Instant now) {
        LocalDate birthDate;
        try {
            birthDate = LocalDate.parse(profile.birthDate());
        } catch (DateTimeParseException e) {
            log.warn("AD_AGE_UNKNOWN reason=UNPARSABLE_BIRTH_DATE userId={}", profile.userId());
            return false;
        }
        return !AgeGroupCalculator.isMinorInUserZone(birthDate, now, profile.timezone());
    }
}
