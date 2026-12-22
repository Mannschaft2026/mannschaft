package com.mannschaft.app.notification;

import com.mannschaft.app.committee.service.CommitteeAccessGuard;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.common.featuregate.FeatureGateErrorCode;
import com.mannschaft.app.notification.dto.PreferenceUpdateRequest;

import com.mannschaft.app.notification.repository.NotificationPreferenceRepository;
import com.mannschaft.app.notification.repository.NotificationSettingsRepository;
import com.mannschaft.app.notification.repository.NotificationTypePreferenceRepository;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.notification.service.NotificationPreferenceService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.MessageSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 陣 A3-1（戦役 CMP-261201-2347）: 通知設定の COMMITTEE スコープは、範囲外（委員会）が閉じている間は 403 FEATURE_GATE_001 で拒否する。
 * 委員会側の資格検証（{@link CommitteeAccessGuard}）へ届く前に止め、保存もしない。ON では従来どおり資格検証へ進む。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("陣 A3-1: 通知設定の COMMITTEE スコープ閉鎖（単体）")
class NotificationPreferenceCommitteeClosureTest {

    private static final Long USER_ID = 1L;
    private static final Long COMMITTEE_ID = 77L;

    @Mock private NotificationPreferenceRepository preferenceRepository;
    @Mock private NotificationTypePreferenceRepository typePreferenceRepository;
    @Mock private NotificationSettingsRepository settingsRepository;
    @Mock private NotificationMapper notificationMapper;
    @Mock private NameResolverService nameResolverService;
    @Mock private MessageSource messageSource;
    @Mock private AccessControlService accessControlService;
    @Mock private CommitteeAccessGuard committeeAccessGuard;
    @Mock private ExtendedScopeGate extendedScopeGate;
    @InjectMocks private NotificationPreferenceService preferenceService;

    private static PreferenceUpdateRequest request(String scopeType, Long scopeId) {
        return new PreferenceUpdateRequest(scopeType, scopeId, false);
    }

    @Test
    @DisplayName("閉鎖中: COMMITTEE は 403 FEATURE_GATE_001・委員会の資格検証にも保存にも届かない")
    void 閉鎖中は委員会スコープを拒否() {
        given(extendedScopeGate.isClosed()).willReturn(true);
        given(extendedScopeGate.isOpen()).willReturn(false);

        assertThatThrownBy(() -> preferenceService.updatePreference(USER_ID, request("COMMITTEE", COMMITTEE_ID)))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(FeatureGateErrorCode.FEATURE_GATE_001));

        verifyNoInteractions(committeeAccessGuard);
        verify(preferenceRepository, never()).save(any());
    }

    @Test
    @DisplayName("ON（回帰）: COMMITTEE は従来どおり委員会メンバーの資格検証へ進む")
    void ONでは従来どおり資格検証() {
        given(extendedScopeGate.isClosed()).willReturn(false);
        given(extendedScopeGate.isOpen()).willReturn(true);
        given(preferenceRepository.findByUserIdAndScopeTypeAndScopeId(USER_ID, "COMMITTEE", COMMITTEE_ID))
                .willReturn(java.util.Optional.empty());

        try {
            preferenceService.updatePreference(USER_ID, request("COMMITTEE", COMMITTEE_ID));
        } catch (RuntimeException ignored) {
            // 保存後のレスポンス組み立てはこの試験の関心外（資格検証に進んだことだけを見る）
        }

        verify(committeeAccessGuard).requireCommitteeMember(COMMITTEE_ID, USER_ID);
    }
}
