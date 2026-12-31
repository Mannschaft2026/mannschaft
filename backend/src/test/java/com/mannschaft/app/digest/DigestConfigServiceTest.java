package com.mannschaft.app.digest;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.digest.dto.DigestConfigRequest;
import com.mannschaft.app.digest.dto.DigestConfigResponse;
import com.mannschaft.app.digest.entity.TimelineDigestConfigEntity;
import com.mannschaft.app.digest.repository.TimelineDigestConfigRepository;
import com.mannschaft.app.digest.service.DigestConfigService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@DisplayName("DigestConfigService 単体テスト")
class DigestConfigServiceTest {

    /** CMP-261124-0159: 共通の門（親チーム上限）。公開側のチームでは従来の所属判定と同じ。 */
    @org.mockito.Mock
    private com.mannschaft.app.common.ScopeContentAccessGate scopeContentAccessGate;

    @org.junit.jupiter.api.BeforeEach
    void delegateScopeContentAccessGate() {
        com.mannschaft.app.support.test.ScopeContentAccessGateDelegation.delegateTo(scopeContentAccessGate, accessControlService);
        // CMP-261229-0332: 変更系の管理者判定は免除なしの門。既定は許可し、拒否のテストだけ上書きする
        org.mockito.Mockito.lenient()
                .when(scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(any(), any(), any()))
                .thenReturn(true);
    }

    @Mock private TimelineDigestConfigRepository configRepository;
    @Mock private DigestMapper digestMapper;
    @Mock private DigestProperties digestProperties;
    @Mock private AccessControlService accessControlService;

    @InjectMocks
    private DigestConfigService service;

    @Nested
    @DisplayName("getConfig")
    class GetConfig {
        @Test
        @DisplayName("異常系: 設定不在でDIGEST_014例外")
        void 取得_不在_例外() {
            given(configRepository.findByScopeTypeAndScopeId(DigestScopeType.TEAM, 1L))
                    .willReturn(Optional.empty());

            assertThatThrownBy(() -> service.getConfig("TEAM", 1L, 100L))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("DIGEST_014"));
        }

        @Test
        @DisplayName("正常系: 設定が返却される")
        void 取得_正常_返却() {
            TimelineDigestConfigEntity entity = TimelineDigestConfigEntity.builder()
                    .scopeType(DigestScopeType.TEAM).scopeId(1L).build();
            given(configRepository.findByScopeTypeAndScopeId(DigestScopeType.TEAM, 1L))
                    .willReturn(Optional.of(entity));
            given(digestMapper.toConfigResponse(entity)).willReturn(
                    new DigestConfigResponse(null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null));

            DigestConfigResponse result = service.getConfig("TEAM", 1L, 100L);
            assertThat(result).isNotNull();
        }
    }

    @Nested
    @DisplayName("管理者でない（門が拒否する）場合(CMP-261229-0332)")
    class Denied {
        @Test
        @DisplayName("AC-2 createOrUpdateConfig は 403 COMMON_002 で設定を引かず保存もしない")
        void AC2_作成更新_門が拒否_403で副作用なし() {
            given(scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(100L, 1L, "TEAM"))
                    .willReturn(false);
            DigestConfigRequest request = new DigestConfigRequest(
                    "TEAM", 1L, "MANUAL", null, null, "SUMMARY", null, null, null, null, null, null, null, "Asia/Tokyo", null, null, null, null, null);

            assertThatThrownBy(() -> service.createOrUpdateConfig(request, 100L))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("COMMON_002"));
            org.mockito.Mockito.verifyNoInteractions(configRepository);
        }

        @Test
        @DisplayName("AC-3 deleteConfig は設定の検索より前に 403 COMMON_002")
        void AC3_削除_門が拒否_403で副作用なし() {
            given(scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(100L, 1L, "TEAM"))
                    .willReturn(false);

            assertThatThrownBy(() -> service.deleteConfig("TEAM", 1L, 100L))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("COMMON_002"));
            org.mockito.Mockito.verifyNoInteractions(configRepository);
        }
    }

    @Nested
    @DisplayName("deleteConfig")
    class DeleteConfig {
        @Test
        @DisplayName("異常系: 設定不在でDIGEST_014例外")
        void 削除_不在_例外() {
            given(configRepository.findByScopeTypeAndScopeId(DigestScopeType.TEAM, 1L))
                    .willReturn(Optional.empty());

            assertThatThrownBy(() -> service.deleteConfig("TEAM", 1L, 100L))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("DIGEST_014"));
        }

        @Test
        @DisplayName("正常系: 設定が無効化される")
        void 削除_正常_無効化() {
            TimelineDigestConfigEntity entity = TimelineDigestConfigEntity.builder()
                    .scopeType(DigestScopeType.TEAM).scopeId(1L).isEnabled(true).build();
            given(configRepository.findByScopeTypeAndScopeId(DigestScopeType.TEAM, 1L))
                    .willReturn(Optional.of(entity));
            given(configRepository.save(any())).willReturn(entity);

            service.deleteConfig("TEAM", 1L, 100L);
            verify(configRepository).save(any());
        }
    }

    @Nested
    @DisplayName("createOrUpdateConfig")
    class CreateOrUpdateConfig {
        @Test
        @DisplayName("異常系: 無効なタイムゾーンでDIGEST_022例外")
        void 作成_無効タイムゾーン_例外() {
            DigestConfigRequest request = new DigestConfigRequest(
                    "TEAM", 1L, "MANUAL", null, null, "SUMMARY", null, null, null, null, null, null, null, "Invalid/Zone", null, null, null, null, null);

            assertThatThrownBy(() -> service.createOrUpdateConfig(request, 100L))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("DIGEST_022"));
        }

        @Test
        @DisplayName("異常系: WEEKLY指定で曜日範囲外でDIGEST_016例外")
        void 作成_曜日範囲外_例外() {
            DigestConfigRequest request = new DigestConfigRequest(
                    "TEAM", 1L, "WEEKLY", LocalTime.of(9, 0), 7, "SUMMARY", null, null, null, null, null, null, null, "Asia/Tokyo", null, null, null, null, null);

            assertThatThrownBy(() -> service.createOrUpdateConfig(request, 100L))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("DIGEST_016"));
        }

        @Test
        @DisplayName("異常系: DAILY指定で時刻なしでDIGEST_023例外")
        void 作成_時刻なし_例外() {
            DigestConfigRequest request = new DigestConfigRequest(
                    "TEAM", 1L, "DAILY", null, null, "SUMMARY", null, null, null, null, null, null, null, "Asia/Tokyo", null, null, null, null, null);

            assertThatThrownBy(() -> service.createOrUpdateConfig(request, 100L))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("DIGEST_023"));
        }

        @Test
        @DisplayName("更新時 → save に渡るのが findById の同一インスタンスかつ id 保持（toBuilder廃止回帰）")
        void 更新_savesOriginalInstanceWithIdPreserved() throws Exception {
            // 既存設定（id をリフレクションでセット）
            TimelineDigestConfigEntity entity = TimelineDigestConfigEntity.builder()
                    .scopeType(DigestScopeType.TEAM).scopeId(1L)
                    .scheduleType(ScheduleType.MANUAL).digestStyle(DigestStyle.SUMMARY)
                    .autoPublish(false).includeReactions(true).includePolls(true)
                    .includeDiffFromPrevious(false).minPostsThreshold(3).maxPostsPerDigest(20)
                    .timezone("Asia/Tokyo").contentMaxChars(2000).language("ja")
                    .isEnabled(true).createdBy(1L)
                    .build();
            java.lang.reflect.Field idField = findField(entity.getClass(), "id");
            idField.setAccessible(true);
            idField.set(entity, 100L);

            DigestProperties.Defaults defaults = new DigestProperties.Defaults();
            given(digestProperties.getDefaults()).willReturn(defaults);
            given(configRepository.findByScopeTypeAndScopeId(DigestScopeType.TEAM, 1L))
                    .willReturn(Optional.of(entity));
            given(configRepository.save(any())).willReturn(entity);

            DigestConfigRequest request = new DigestConfigRequest(
                    "TEAM", 1L, "MANUAL", null, null, "SUMMARY", null, null, null, null, null, null, null, "Asia/Tokyo", null, null, null, null, null);
            service.createOrUpdateConfig(request, 1L);

            ArgumentCaptor<TimelineDigestConfigEntity> captor =
                    ArgumentCaptor.forClass(TimelineDigestConfigEntity.class);
            verify(configRepository).save(captor.capture());
            // save に渡るのが findById の同一インスタンスかつ id を保持していることを検証
            assertThat(captor.getValue()).isSameAs(entity);
            assertThat(captor.getValue().getId()).isEqualTo(100L);
        }

        @org.junit.jupiter.params.ParameterizedTest(name = "現状={0} 送信={1} → {2}")
        @org.junit.jupiter.params.provider.CsvSource(nullValues = "null", value = {
                "null,null,true", "null,false,false", "null,true,true",
                "false,null,false", "false,true,true", "true,null,true", "true,false,false"})
        @DisplayName("AC-1 isEnabled は省略(null)なら更新で現状維持・新規で true、指定すれば反映する")
        void AC1_isEnabledの遷移(Boolean current, Boolean sent, boolean expected) {
            given(digestProperties.getDefaults()).willReturn(new DigestProperties.Defaults());
            TimelineDigestConfigEntity entity = current == null ? null : TimelineDigestConfigEntity.builder()
                    .scopeType(DigestScopeType.TEAM).scopeId(1L).isEnabled(current).build();
            given(configRepository.findByScopeTypeAndScopeId(DigestScopeType.TEAM, 1L))
                    .willReturn(Optional.ofNullable(entity));
            given(configRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

            service.createOrUpdateConfig(new DigestConfigRequest(
                    "TEAM", 1L, "MANUAL", null, null, "SUMMARY", null, null, null, null, null, null, null,
                    "Asia/Tokyo", null, null, null, null, sent), 1L);

            ArgumentCaptor<TimelineDigestConfigEntity> captor =
                    ArgumentCaptor.forClass(TimelineDigestConfigEntity.class);
            verify(configRepository).save(captor.capture());
            assertThat(captor.getValue().getIsEnabled()).isEqualTo(expected);
        }

        private java.lang.reflect.Field findField(Class<?> clazz, String name) throws NoSuchFieldException {
            while (clazz != null) {
                try {
                    return clazz.getDeclaredField(name);
                } catch (NoSuchFieldException e) {
                    clazz = clazz.getSuperclass();
                }
            }
            throw new NoSuchFieldException(name);
        }
    }
}
