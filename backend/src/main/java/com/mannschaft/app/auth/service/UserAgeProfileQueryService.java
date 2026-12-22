package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * 他ドメインが年齢判定に使う生年月日・timezone の読み取り専用の窓口（CMP-261216-1823）。
 *
 * <p>ここでは年齢を判定しない。判定は呼び出し側が {@code AgeGroupCalculator} で行う。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class UserAgeProfileQueryService {

    /** 1 クエリで照会する ID の上限。 */
    static final int CHUNK_SIZE = 1000;

    private final UserRepository userRepository;

    /**
     * 年齢を確定するための情報。
     *
     * @param userId    利用者 ID
     * @param birthDate 復号済みの生年月日（形式は未検証）
     * @param timezone  利用者の timezone
     */
    public record AgeProfile(Long userId, String birthDate, String timezone) {
    }

    /**
     * {@code birth_year <= maxBirthYear} かつ生年月日を持つ利用者の情報を chunk 単位で返す。
     * それ以外の利用者（明らかな未成年・年齢不明・存在しない ID）は結果に含めない。
     *
     * @param userIds      対象（null 要素・重複可）
     * @param maxBirthYear 成人でありうる生年の上限
     * @return 該当する利用者の情報（順序は不定）
     */
    public List<AgeProfile> findAgeProfiles(Collection<Long> userIds, int maxBirthYear) {
        List<Long> ids = userIds.stream().filter(Objects::nonNull).distinct().toList();
        List<AgeProfile> result = new ArrayList<>();
        for (int from = 0; from < ids.size(); from += CHUNK_SIZE) {
            List<Long> chunk = ids.subList(from, Math.min(from + CHUNK_SIZE, ids.size()));
            userRepository.findAgeProfiles(chunk, maxBirthYear).forEach(row ->
                    result.add(new AgeProfile((Long) row[0], (String) row[1], (String) row[2])));
        }
        return result;
    }
}
