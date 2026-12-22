package com.mannschaft.app.seal.service;

import com.mannschaft.app.seal.SealVariant;
import com.mannschaft.app.seal.entity.ElectronicSealEntity;
import com.mannschaft.app.seal.repository.ElectronicSealRepository;
import com.mannschaft.app.seal.spi.OwnedSeal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link OwnedSealLookupService} の単体テスト（先行リリース 陣 A4-5 T9。CMP-261201-2347）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("OwnedSealLookupService 単体テスト（A4-5 T9）")
class OwnedSealLookupServiceTest {

    @Mock
    private ElectronicSealRepository sealRepository;

    @InjectMocks
    private OwnedSealLookupService lookup;

    @Test
    @DisplayName("本人の有効な印鑑は ID・所有者・DB のバリアントを返す")
    void 本人の印鑑を返す() {
        ElectronicSealEntity seal = ElectronicSealEntity.builder()
                .userId(10L).variant(SealVariant.FIRST_NAME).displayText("太郎").svgData("<svg/>").sealHash("h").build();
        ReflectionTestUtils.setField(seal, "id", 50L);
        given(sealRepository.findByIdAndUserId(50L, 10L)).willReturn(Optional.of(seal));

        assertThat(lookup.findOwnedSeal(50L, 10L)).contains(new OwnedSeal(50L, 10L, "FIRST_NAME"));
    }

    @Test
    @DisplayName("他人・不在・論理削除済み（いずれも findByIdAndUserId が空）は空")
    void 該当しなければ空() {
        given(sealRepository.findByIdAndUserId(50L, 10L)).willReturn(Optional.empty());

        assertThat(lookup.findOwnedSeal(50L, 10L)).isEmpty();
    }

    @Test
    @DisplayName("印鑑 ID・所有者が null なら照会せず空")
    void nullは照会しない() {
        assertThat(lookup.findOwnedSeal(null, 10L)).isEmpty();
        assertThat(lookup.findOwnedSeal(50L, null)).isEmpty();
        verifyNoInteractions(sealRepository);
    }
}
