package com.mannschaft.app.parking;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.parking.dto.ParkingSettingsResponse;
import com.mannschaft.app.parking.dto.UpdateSettingsRequest;
import com.mannschaft.app.parking.entity.ParkingSettingsEntity;
import com.mannschaft.app.parking.repository.ParkingSettingsRepository;
import com.mannschaft.app.parking.service.ParkingSettingsService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@DisplayName("ParkingSettingsService 単体テスト")
class ParkingSettingsServiceTest {

    @Mock private ParkingSettingsRepository settingsRepository;
    @Mock private ParkingMapper parkingMapper;

    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;
    @InjectMocks private ParkingSettingsService service;

    private static final Long USER_ID = 100L;

    @Nested
    @DisplayName("getSettings")
    class GetSettings {

        @Test
        @DisplayName("正常系: 設定不在の場合デフォルト値が返却される")
        void 取得_不在_デフォルト返却() {
            // Given
            given(settingsRepository.findByScopeTypeAndScopeId("TEAM", 1L)).willReturn(Optional.empty());
            given(parkingMapper.toSettingsResponse(any(ParkingSettingsEntity.class)))
                    .willReturn(new ParkingSettingsResponse(null, "TEAM", 1L, 1, 3, 14, false, true));

            // When
            ParkingSettingsResponse result = service.getSettings("TEAM", 1L, USER_ID);

            // Then
            assertThat(result).isNotNull();
        }
    }

    @Nested
    @DisplayName("updateSettings")
    class UpdateSettings {

        @Test
        @DisplayName("正常系: 設定が更新される")
        void 更新_正常_保存() {
            // Given
            ParkingSettingsEntity entity = ParkingSettingsEntity.builder()
                    .scopeType("TEAM").scopeId(1L).build();
            given(settingsRepository.findByScopeTypeAndScopeId("TEAM", 1L))
                    .willReturn(Optional.of(entity));
            given(settingsRepository.save(any(ParkingSettingsEntity.class))).willReturn(entity);
            given(parkingMapper.toSettingsResponse(any(ParkingSettingsEntity.class)))
                    .willReturn(new ParkingSettingsResponse(1L, "TEAM", 1L, 2, 5, 30, true, true));

            UpdateSettingsRequest req = new UpdateSettingsRequest(2, 5, 30, true, null);

            // When
            ParkingSettingsResponse result = service.updateSettings("TEAM", 1L, req, true);

            // Then
            assertThat(result).isNotNull();
            verify(settingsRepository).save(any(ParkingSettingsEntity.class));
        }

        @Test
        @DisplayName("正常系: visitorSelfCheckInAllowed を指定すると切り替わり、省略（null）なら現在値を保つ（CMP-261209-0440）")
        void 更新_本人チェックイン可否_指定は反映_省略は保持() {
            ParkingSettingsEntity entity = ParkingSettingsEntity.builder()
                    .scopeType("TEAM").scopeId(1L).build();
            assertThat(entity.getVisitorSelfCheckInAllowed()).as("既定は true").isTrue();
            given(settingsRepository.findByScopeTypeAndScopeId("TEAM", 1L)).willReturn(Optional.of(entity));
            given(settingsRepository.save(any(ParkingSettingsEntity.class))).willReturn(entity);

            service.updateSettings("TEAM", 1L, new UpdateSettingsRequest(1, 2, 30, true, false), true);
            assertThat(entity.getVisitorSelfCheckInAllowed()).isFalse();

            service.updateSettings("TEAM", 1L, new UpdateSettingsRequest(1, 3, 30, true, null), true);
            assertThat(entity.getVisitorSelfCheckInAllowed()).as("省略は現在値を保つ").isFalse();
            assertThat(entity.getMaxVisitorReservationsPerDay()).isEqualTo(3);

            service.updateSettings("TEAM", 1L, new UpdateSettingsRequest(1, 3, 30, true, true), true);
            assertThat(entity.getVisitorSelfCheckInAllowed()).isTrue();
        }

        @Test
        @DisplayName("異常系: canManage=false（ADMIN / MANAGE_PARKING 保有者以外）は COMMON_002 で拒否し、保存しない（CMP-261209-0503）")
        void 更新_権限なし_COMMON002() {
            assertThatThrownBy(() -> service.updateSettings("TEAM", 1L,
                    new UpdateSettingsRequest(2, 5, 30, true, null), false))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("COMMON_002"));
            verify(settingsRepository, never()).save(any());
            verify(settingsRepository, never()).findByScopeTypeAndScopeId(any(), any());
        }
    }
}
