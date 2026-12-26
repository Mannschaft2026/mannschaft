package com.mannschaft.app.gdpr;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.gdpr.service.PersonalDataCollector;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261216-1824 本人データエクスポート（{@link PersonalDataCollector}）に地域コードが入ることの受け入れテスト
 * （試練 / red 先行）。地域4列は暗号化列なので、実 MySQL で永続→再読込した値で検査する。
 * 出力先は account.json の {@code prefectureCode} / {@code cityCode}（復号済みの値。hash は本人データではないので出さない）。
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261216-1824 本人データエクスポートの地域コード（試練）")
class PersonalDataRegionCodeExportIT extends AbstractMySqlIntegrationTest {

    @Autowired private PersonalDataCollector collector;
    @Autowired private UserRepository userRepository;
    @Autowired private EncryptionService encryptionService;
    @Autowired private ObjectMapper objectMapper;

    @Test
    @DisplayName("AC-13: account.json に都道府県コード（13）と市区町村コード（13101）が入る")
    void ac13_エクスポートに地域コードが入る() throws Exception {
        UserEntity user = userRepository.saveAndFlush(UserEntity.builder()
                .email("cmp1824-gdpr-" + UUID.randomUUID() + "@example.com")
                .passwordHash("{noop}unused")
                .lastName("試練").firstName("出力").displayName("出力試練")
                .status(UserEntity.UserStatus.ACTIVE).isSearchable(false)
                .locale("ja").timezone("Asia/Tokyo")
                .postalCode("1000001")
                .prefectureCode("13").prefectureCodeHash(encryptionService.hmac("13"))
                .cityCode("13101").cityCodeHash(encryptionService.hmac("13101"))
                .build());

        Map<String, String> files = collector.collect(user.getId(), Set.of("account"));
        JsonNode account = objectMapper.readTree(files.get("account.json"));

        assertThat(account.path("prefectureCode").asText(null)).isEqualTo("13");
        assertThat(account.path("cityCode").asText(null)).isEqualTo("13101");
        assertThat(files.get("account.json")).as("hash は出さない")
                .doesNotContain(encryptionService.hmac("13101"));
    }
}
