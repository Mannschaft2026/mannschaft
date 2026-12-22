package com.mannschaft.app.payment;

import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.payment.entity.ContentPaymentGateEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.repository.ContentPaymentGateRepository;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.repository.PaymentItemRepository;
import com.mannschaft.app.payment.service.PaymentGateService;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 決済無効（範囲外の閉鎖中）は有料設定のコンテンツを無料扱いにする（戦役 CMP-261201-2347 陣 A3-2、
 * 先行リリース決定事項 2「決済が無効な間、有料設定のコンテンツは無料扱いにする」）。
 *
 * <p>閉鎖中は {@link PaymentGateService} の全入口が「ゲートが 1 件も無い」ときと同じ結果を返す
 * （accessible=true・titleHidden=false・requiredItems=[]）。支払い状況・ゲート設定は読まない。
 * 呼び出し側の契約違反（ID・scope の欠落、POST/ANNOUNCEMENT の旧 batch 入口）を HIDDEN に倒す既存の守りは、
 * 課金とは別の問題なので閉鎖中も変えない。開いているときの従来の判定は {@link PaymentGateServiceTest} が固める
 * （同クラスの全試験は未スタブ＝開いている状態で走る）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("PaymentGateService 閉鎖中は無料扱い（陣 A3-2）")
class PaymentGateServiceClosureTest {

    @Mock private ContentPaymentGateRepository contentPaymentGateRepository;
    @Mock private MemberPaymentRepository memberPaymentRepository;
    @Mock private PaymentItemRepository paymentItemRepository;
    @Mock private ExtendedScopeGate extendedScopeGate;

    @InjectMocks
    private PaymentGateService service;

    private static final String SCHEDULE = "SCHEDULE";
    private static final String POST = "POST";
    private static final Long CONTENT_ID = 500L;
    private static final Long VIEWER = 42L;

    private static final GateCheckResponse FREE = new GateCheckResponse(true, false, List.of());

    private static ContentGateTarget teamTarget(Long id) {
        return new ContentGateTarget(id, 77L, null);
    }

    @Nested
    @DisplayName("閉鎖中")
    class Closed {

        @BeforeEach
        void closed() {
            given(extendedScopeGate.isClosed()).willReturn(true);
        }

        @Test
        @DisplayName("scope 束縛の単体判定: 未払いのゲート（タイトル秘匿つき）があっても accessible=true・titleHidden=false・requiredItems=[]")
        void 単体判定は無料扱い() {
            GateCheckResponse result = service.checkAccess(POST, CONTENT_ID, VIEWER, teamTarget(CONTENT_ID));

            assertThat(result).usingRecursiveComparison().isEqualTo(FREE);
            verifyNoInteractions(contentPaymentGateRepository, memberPaymentRepository, paymentItemRepository);
        }

        @Test
        @DisplayName("旧 3 引数の単体判定（POST 以外）: 無料扱い")
        void 旧単体判定は無料扱い() {
            assertThat(service.checkAccess(SCHEDULE, CONTENT_ID, VIEWER)).usingRecursiveComparison().isEqualTo(FREE);
            verifyNoInteractions(contentPaymentGateRepository, memberPaymentRepository, paymentItemRepository);
        }

        @Test
        @DisplayName("本文 preview の判定: 無料扱い")
        void preview判定は無料扱い() {
            assertThat(service.checkAccessForPreview(POST, CONTENT_ID, VIEWER, teamTarget(CONTENT_ID)))
                    .usingRecursiveComparison().isEqualTo(FREE);
            verifyNoInteractions(contentPaymentGateRepository, memberPaymentRepository, paymentItemRepository);
        }

        @Test
        @DisplayName("scope 束縛の一括判定（通常・preview）: 全件無料扱い")
        void 一括判定は無料扱い() {
            Map<Long, ContentGateTarget> targets = Map.of(1L, teamTarget(1L), 2L, new ContentGateTarget(2L, null, 88L));

            assertThat(service.checkAccessBatch(POST, List.of(1L, 2L), VIEWER, targets))
                    .usingRecursiveComparison().isEqualTo(Map.of(1L, FREE, 2L, FREE));
            assertThat(service.checkAccessBatchForPreview(POST, List.of(1L, 2L), VIEWER, targets))
                    .usingRecursiveComparison().isEqualTo(Map.of(1L, FREE, 2L, FREE));
            verifyNoInteractions(contentPaymentGateRepository, memberPaymentRepository, paymentItemRepository);
        }

        @Test
        @DisplayName("旧 3 引数の一括判定（POST 以外）: 全件無料扱い")
        void 旧一括判定は無料扱い() {
            assertThat(service.checkAccessBatch(SCHEDULE, List.of(1L, 2L), VIEWER))
                    .usingRecursiveComparison().isEqualTo(Map.of(1L, FREE, 2L, FREE));
            verifyNoInteractions(contentPaymentGateRepository, memberPaymentRepository, paymentItemRepository);
        }

        @Test
        @DisplayName("ゲート付きコンテンツの集合は空・hasGate は false（検索の除外条件にも効かない）")
        void ゲート付き集合は空() {
            assertThat(service.findGatedContentIds(POST)).isEmpty();
            assertThat(service.hasGate(POST, CONTENT_ID)).isFalse();
            verifyNoInteractions(contentPaymentGateRepository);
        }

        @Test
        @DisplayName("呼び出し側の契約違反（target 欠落・scope 不正）は課金と無関係なので閉鎖中も HIDDEN のまま")
        void 契約違反はHIDDENのまま() {
            GateCheckResponse hidden = new GateCheckResponse(false, true, List.of());

            assertThat(service.checkAccess(POST, CONTENT_ID, VIEWER, null)).usingRecursiveComparison().isEqualTo(hidden);
            assertThat(service.checkAccessForPreview(POST, CONTENT_ID, VIEWER,
                    new ContentGateTarget(CONTENT_ID, 77L, 88L))).usingRecursiveComparison().isEqualTo(hidden);
            assertThat(service.checkAccessBatch(POST, List.of(1L), VIEWER, Map.of()))
                    .usingRecursiveComparison().isEqualTo(Map.of(1L, hidden));
            assertThat(service.checkAccessBatch(POST, List.of(1L), VIEWER))
                    .as("POST の旧 batch 入口は scope 不明のため HIDDEN（閉鎖と無関係の守り）")
                    .usingRecursiveComparison().isEqualTo(Map.of(1L, hidden));
        }
    }

    @Nested
    @DisplayName("開いているとき（回帰）")
    class Open {

        @Test
        @DisplayName("未払いのゲートは従来どおりロック（accessible=false・requiredItems に未払い項目）")
        void 開いていれば従来どおりロック() {
            given(extendedScopeGate.isClosed()).willReturn(false);
            ContentPaymentGateEntity gate = ContentPaymentGateEntity.builder()
                    .id(1L).paymentItemId(10L).contentType(POST).contentId(CONTENT_ID).isTitleHidden(false).build();
            PaymentItemEntity item = PaymentItemEntity.builder().id(10L).teamId(77L).name("月会費")
                    .type(com.mannschaft.app.payment.PaymentItemType.MONTHLY_FEE)
                    .amount(new BigDecimal("1000")).currency("JPY").build();
            given(contentPaymentGateRepository.findByContentTypeAndContentIdIn(eq(POST), any()))
                    .willReturn(List.of(gate));
            given(paymentItemRepository.findAllById(any())).willReturn(List.of(item));
            given(memberPaymentRepository.findValidPaidPaymentItemIds(eq(VIEWER), anyList())).willReturn(List.of());

            GateCheckResponse result = service.checkAccess(POST, CONTENT_ID, VIEWER, teamTarget(CONTENT_ID));

            assertThat(result.isAccessible()).isFalse();
            assertThat(result.isTitleHidden()).isFalse();
            assertThat(result.getRequiredItems()).hasSize(1);
        }

        @Test
        @DisplayName("ゲート集合は従来どおりリポジトリから引く")
        void 開いていればゲート集合を引く() {
            given(extendedScopeGate.isClosed()).willReturn(false);
            given(contentPaymentGateRepository.findDistinctContentIdsByContentType(POST)).willReturn(List.of(5L));
            given(contentPaymentGateRepository.findByContentTypeAndContentId(POST, CONTENT_ID))
                    .willReturn(List.of(ContentPaymentGateEntity.builder().id(1L).build()));

            assertThat(service.findGatedContentIds(POST)).containsExactly(5L);
            assertThat(service.hasGate(POST, CONTENT_ID)).isTrue();
        }
    }
}
