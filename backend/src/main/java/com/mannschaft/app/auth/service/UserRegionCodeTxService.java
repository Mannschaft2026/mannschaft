package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.postal.RegionCodes;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 地域4列の読み書きの取引（auth 内で閉じる。CMP-261216-1824）。
 *
 * <p>マスタ参照（postal ドメイン）は取引の外で行うため、書き込みは行ロックのうえで郵便番号・国・locale を
 * 読み直し、割り出しに使った値から変わっていない行だけを更新する。変わっていた行は、その変更で発行された
 * イベントが最新の値から書く。</p>
 */
@Service
@RequiredArgsConstructor
public class UserRegionCodeTxService {

    private final UserRepository userRepository;
    private final EncryptionService encryptionService;

    /**
     * 割り出しの元になる値を読む（郵便番号は暗号文のまま）。
     *
     * @param ids 対象ユーザー ID
     * @return 存在する（削除されていない）ユーザーの行
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public List<Source> readSources(List<Long> ids) {
        return userRepository.findRegionCodeSourceRows(ids).stream().map(Source::of).toList();
    }

    /**
     * 主キーで行ロックし、元の値が変わっていない行の地域4列をまとめて更新する（割り出せなければ4列とも null）。
     *
     * <p>地域の hash が変わらない行は書かない。</p>
     *
     * @param updates 割り出し結果
     * @return 元の値が変わっていた（または削除された）ため飛ばした件数
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int write(List<Update> updates) {
        if (updates.isEmpty()) {
            return 0;
        }
        // 主キー指定で取る（範囲ロックにすると新規登録の INSERT を待たせる）。
        Map<Long, UserRepository.RegionCodeSourceRow> current = new HashMap<>();
        userRepository.lockRegionCodeSourceRows(updates.stream().map(u -> u.source().userId()).toList())
                .forEach(row -> current.put(row.getId(), row));
        int skipped = 0;
        for (Update update : updates) {
            Source source = update.source();
            UserRepository.RegionCodeSourceRow row = current.get(source.userId());
            if (row == null || !source.equals(Source.of(row))) {
                skipped++;
                continue;
            }
            RegionCodes codes = update.codes();
            String prefectureHash = encryptionService.hmac(codes.prefectureCode());
            String cityHash = encryptionService.hmac(codes.cityCode());
            if (Objects.equals(prefectureHash, row.getPrefectureCodeHash())
                    && Objects.equals(cityHash, row.getCityCodeHash())) {
                continue;
            }
            userRepository.updateRegionCodeColumns(source.userId(),
                    encryptNullable(codes.prefectureCode()), prefectureHash,
                    encryptNullable(codes.cityCode()), cityHash);
        }
        return skipped;
    }

    /** {@link com.mannschaft.app.common.EncryptedStringConverter} と同じ暗号化（null はそのまま）。 */
    private String encryptNullable(String value) {
        return value == null ? null : encryptionService.encrypt(value);
    }

    /** 割り出しの元になる値。 */
    public record Source(Long userId, String encryptedPostalCode, String countryCode, String locale) {
        private static Source of(UserRepository.RegionCodeSourceRow row) {
            return new Source(row.getId(), row.getPostalCode(), row.getCountryCode(), row.getLocale());
        }
    }

    /** 書き込む内容。 */
    public record Update(Source source, RegionCodes codes) {
    }
}
