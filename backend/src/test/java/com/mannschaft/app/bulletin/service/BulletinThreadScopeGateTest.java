package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.BulletinErrorCode;
import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard;
import com.mannschaft.app.common.featuregate.FeatureGateErrorCode;
import com.mannschaft.app.village.VillageErrorCode;
import com.mannschaft.app.village.service.VillageBulletinAccessService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

@ExtendWith(MockitoExtension.class)
@DisplayName("BulletinThreadScopeGate（陣 A3-5）")
class BulletinThreadScopeGateTest {

    private static final Long USER_ID = 100L;
    private static final UUID VILLAGE_ID = UUID.fromString("0192e3a0-0000-7000-8000-000000000001");

    @Mock
    private ExtendedScopeTypeGuard scopeTypeGuard;
    @Mock
    private VillageBulletinAccessService villageAccess;
    @Mock
    private BulletinThreadRepository threadRepository;

    private BulletinThreadScopeGate gate() {
        return new BulletinThreadScopeGate(scopeTypeGuard, villageAccess, threadRepository);
    }

    private BulletinThreadEntity thread(ScopeType type) {
        return BulletinThreadEntity.builder().scopeType(type).scopeId(0L).scopeVillageId(VILLAGE_ID).build();
    }

    @Test
    @DisplayName("閉鎖中、村のスレッドが見える人には FEATURE_GATE_001（村の閲覧判定の後）")
    void 見える人には閉鎖の403() {
        given(scopeTypeGuard.shouldExcludeOutOfScope()).willReturn(true);
        Mockito.doThrow(new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001))
                .when(scopeTypeGuard).requireInScope(ScopeType.VILLAGE);

        assertThatThrownBy(() -> gate().requireOpenForViewer(thread(ScopeType.VILLAGE), USER_ID))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(FeatureGateErrorCode.FEATURE_GATE_001));
        Mockito.verify(villageAccess).checkVillageBulletinViewAccess(VILLAGE_ID, USER_ID);
    }

    @Test
    @DisplayName("L1: 村のスレッドが見えない人には閉鎖コードを返さず素通し（従来の応答に任せる）")
    void 見えない人は素通し() {
        given(scopeTypeGuard.shouldExcludeOutOfScope()).willReturn(true);
        Mockito.doThrow(new BusinessException(VillageErrorCode.VILLAGE_NOT_FOUND))
                .when(villageAccess).checkVillageBulletinViewAccess(VILLAGE_ID, USER_ID);

        assertThatCode(() -> gate().requireOpenForViewer(thread(ScopeType.VILLAGE), USER_ID))
                .doesNotThrowAnyException();
        Mockito.verify(scopeTypeGuard, Mockito.never()).requireInScope(Mockito.any());
    }

    @Test
    @DisplayName("大会スレッドは呼び出し側が閲覧判定済みとして、閉鎖中は FEATURE_GATE_001（村の判定は呼ばない）")
    void 大会は閉鎖の403() {
        given(scopeTypeGuard.shouldExcludeOutOfScope()).willReturn(true);
        Mockito.doThrow(new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001))
                .when(scopeTypeGuard).requireInScope(ScopeType.TOURNAMENT);

        assertThatThrownBy(() -> gate().requireOpenForViewer(thread(ScopeType.TOURNAMENT), USER_ID))
                .isInstanceOf(BusinessException.class);
        Mockito.verifyNoInteractions(villageAccess);
    }

    @Test
    @DisplayName("範囲内のスレッド・開放中・null は何もしない")
    void 範囲内と開放中は何もしない() {
        assertThatCode(() -> {
            gate().requireOpenForViewer(thread(ScopeType.TEAM), USER_ID);
            gate().requireOpenForViewer((BulletinThreadEntity) null, USER_ID);
        }).doesNotThrowAnyException();
        given(scopeTypeGuard.shouldExcludeOutOfScope()).willReturn(false);
        assertThatCode(() -> gate().requireOpenForViewer(thread(ScopeType.VILLAGE), USER_ID))
                .doesNotThrowAnyException();
        Mockito.verifyNoInteractions(villageAccess);
    }

    @Test
    @DisplayName("ID 指定: 不在は従来どおり BULLETIN_002")
    void 不在は404() {
        given(threadRepository.findById(1L)).willReturn(Optional.empty());

        assertThatThrownBy(() -> gate().requireOpenForViewer(1L, USER_ID))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(BulletinErrorCode.THREAD_NOT_FOUND));
    }

    @Test
    @DisplayName("H-new1: 書き込み経路の本人は村の閲覧判定を通さずに FEATURE_GATE_001（村を抜けた元の所属者でも）")
    void 本人は閲覧判定を通さず閉鎖の403() {
        given(scopeTypeGuard.shouldExcludeOutOfScope()).willReturn(true);
        Mockito.doThrow(new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001))
                .when(scopeTypeGuard).requireInScope(ScopeType.VILLAGE);

        assertThatThrownBy(() -> gate().requireOpenForViewer(thread(ScopeType.VILLAGE), USER_ID, USER_ID))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(FeatureGateErrorCode.FEATURE_GATE_001));
        Mockito.verifyNoInteractions(villageAccess);
    }
}
