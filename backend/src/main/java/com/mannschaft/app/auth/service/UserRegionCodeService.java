package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.postal.CountryResolver;
import com.mannschaft.app.postal.PostalRegionCodeService;
import com.mannschaft.app.postal.RegionCodes;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 利用者の地域4列（都道府県・市区町村コードと hash）を郵便番号から割り出し直す（CMP-261216-1824）。
 *
 * <p>取引は {@link UserRegionCodeTxService} に置き、本クラスの再計算は取引を張らずに
 * postal ドメインの公開 Service を呼ぶ（@Transactional をドメイン内に閉じる）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserRegionCodeService {

    private static final String JAPAN = "JP";

    private final UserRepository userRepository;
    private final UserRegionCodeTxService txService;
    private final CountryResolver countryResolver;
    private final PostalRegionCodeService postalRegionCodeService;
    private final EncryptionService encryptionService;

    /**
     * 指定利用者の地域4列を再計算する。マスタ参照は人数によらずまとめ引きする。
     *
     * @param userIds 対象ユーザー ID（存在しない・削除済みは無視する）
     * @return 書き換えなかった件数の内訳
     */
    public Outcome recompute(List<Long> userIds) {
        List<UserRegionCodeTxService.Source> sources = new ArrayList<>();
        List<String> postalCodes = new ArrayList<>();
        int failed = 0;
        for (UserRegionCodeTxService.Source source : txService.readSources(userIds)) {
            try {
                String postalCode = source.encryptedPostalCode() == null
                        ? null : encryptionService.decryptLegacyAware(source.encryptedPostalCode());
                boolean japan = countryResolver.resolve(source.countryCode(), source.locale())
                        .filter(JAPAN::equals).isPresent();
                sources.add(source);
                postalCodes.add(japan ? PostalRegionCodeService.normalizeJapanese(postalCode) : null);
            } catch (RuntimeException e) {
                log.error("地域コードの再計算に失敗（郵便番号を復号できない）: userId={}", source.userId(), e);
                failed++;
            }
        }

        Map<String, RegionCodes> regions = postalRegionCodeService.resolveJapanesePostalCodes(
                postalCodes.stream().filter(Objects::nonNull).toList());

        List<UserRegionCodeTxService.Update> updates = new ArrayList<>(sources.size());
        for (int i = 0; i < sources.size(); i++) {
            String postalCode = postalCodes.get(i);
            RegionCodes codes = postalCode == null
                    ? RegionCodes.none() : regions.getOrDefault(postalCode, RegionCodes.none());
            updates.add(new UserRegionCodeTxService.Update(sources.get(i), codes));
        }
        return new Outcome(failed, txService.write(updates));
    }

    /**
     * 再計算の結果。
     *
     * @param failedCount  郵便番号を復号できず書き換えなかった件数
     * @param skippedCount 読んでから書くまでに値が変わったため飛ばした件数
     */
    public record Outcome(int failedCount, int skippedCount) {
    }

    /**
     * 本人データエクスポート向けに、保存されている地域コードを返す。
     *
     * @param userId 対象ユーザー ID
     * @return 地域コード（未保存・利用者なしは両方 null）
     */
    @Transactional(readOnly = true)
    public RegionCodes findRegionCodes(Long userId) {
        return userRepository.findById(userId)
                .map(user -> new RegionCodes(user.getPrefectureCode(), user.getCityCode()))
                .orElseGet(RegionCodes::none);
    }
}
