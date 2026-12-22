package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.EncryptionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * 他ドメインが年齢判定に使う生年月日・timezone の読み取り専用の窓口（CMP-261216-1823）。
 *
 * <p>ここでは年齢を判定しない。判定は呼び出し側が {@code AgeGroupCalculator} で行う。</p>
 *
 * <p>{@code birth_date} は1件ずつ復号する。復号できない利用者（暗号文の改竄・鍵不一致）は年齢不明として
 * 結果から外し ERROR ログに残す。他の利用者の処理は続ける。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class UserAgeProfileQueryService {

    /** 1 クエリで照会する ID の上限。 */
    static final int CHUNK_SIZE = 1000;

    private final UserRepository userRepository;

    private final EncryptionService encryptionService;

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
     * それ以外の利用者（明らかな未成年・年齢不明・存在しない ID・生年月日を復号できない利用者）は
     * 結果に含めない。
     *
     * @param userIds      対象（null 要素・重複可）
     * @param maxBirthYear 成人でありうる生年の上限
     * @return 該当する利用者の情報（順序は不定）
     */
    public List<AgeProfile> findAgeProfiles(Collection<Long> userIds, int maxBirthYear) {
        List<Long> ids = userIds.stream().filter(Objects::nonNull).distinct().toList();
        List<AgeProfile> result = new ArrayList<>();
        int decryptFailures = 0;
        for (int from = 0; from < ids.size(); from += CHUNK_SIZE) {
            List<Long> chunk = ids.subList(from, Math.min(from + CHUNK_SIZE, ids.size()));
            for (Object[] row : userRepository.findEncryptedAgeProfiles(chunk, maxBirthYear)) {
                Long userId = ((Number) row[0]).longValue();
                String stored = new String((byte[]) row[1], StandardCharsets.UTF_8);
                try {
                    result.add(new AgeProfile(userId, encryptionService.decryptLegacyAware(stored), (String) row[2]));
                } catch (EncryptionService.EncryptionException e) {
                    // 1人の破損で全員を止めない。年齢を確定できないので、この利用者だけを結果から外す。
                    // 平文・暗号文はログに出さない。
                    decryptFailures++;
                    log.error("AGE_PROFILE_UNKNOWN reason=BIRTH_DATE_DECRYPT_FAILED userId={}", userId, e);
                }
            }
        }
        if (decryptFailures > 0) {
            log.error("AGE_PROFILE_DECRYPT_FAILURES count={} requested={}", decryptFailures, ids.size());
        }
        return result;
    }
}
