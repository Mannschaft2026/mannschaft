package com.mannschaft.app.receipt.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.receipt.ReceiptArchiveKind;
import com.mannschaft.app.receipt.ReceiptErrorCode;
import com.mannschaft.app.receipt.ReceiptScopeType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261208-1107: 領収書の管理権限 {@code RECEIPT_MANAGE} の判定（{@link ReceiptManageAccessGuard}）と、
 * 管理用の詳細・PDF の入口（{@link ReceiptManagementReadFacade}）の結線の単体テスト。
 *
 * <p>マスター裁定: 「領収書を確認できるのは、管理者と、権限を委譲された副管理者のみ」。
 * 判定は {@code AccessControlService#checkAdminOrHasPermissionInScope}（ADMIN は通る・SYSTEM_ADMIN のみは通らない・
 * DEPUTY_ADMIN は権限グループで RECEIPT_MANAGE を持つときだけ通る）に一本化する。
 * 実 DB でのロール横断は {@code ReceiptManageRoleMatrixIT}。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261208-1107 領収書の管理権限 RECEIPT_MANAGE の判定")
class ReceiptManageAccessGuardTest {

    private static final Long USER_ID = 7L;
    private static final Long SCOPE_ID = 11L;
    private static final Long RECEIPT_ID = 41L;

    @Mock private AccessControlService accessControlService;

    @InjectMocks private ReceiptManageAccessGuard policy;

    @Test
    @DisplayName("権限名は RECEIPT_MANAGE（Flyway の permissions 登録と一致させる）")
    void permissionName() {
        assertThat(ReceiptManageAccessGuard.RECEIPT_MANAGE).isEqualTo("RECEIPT_MANAGE");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = ReceiptScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("ADMIN または RECEIPT_MANAGE を持つ DEPUTY_ADMIN（checkAdminOrHasPermissionInScope が通る）は通る")
    void allowed(ReceiptScopeType scopeType) {
        assertThatCode(() -> policy.requireManage(USER_ID, scopeType, SCOPE_ID)).doesNotThrowAnyException();
        verify(accessControlService).checkAdminOrHasPermissionInScope(USER_ID, SCOPE_ID, scopeType.name(), "RECEIPT_MANAGE");
        // ADMIN/DEPUTY_ADMIN 一律の旧判定へ戻っていないこと
        verify(accessControlService, never()).checkAdminOrAbove(anyLong(), anyLong(), anyString());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = ReceiptScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("委譲なし DEPUTY_ADMIN・MEMBER・SUPPORTER・SYSTEM_ADMIN のみ（checkAdminOrHasPermissionInScope が 403）は 403 COMMON_002")
    void denied(ReceiptScopeType scopeType) {
        doThrow(new BusinessException(CommonErrorCode.COMMON_002)).when(accessControlService)
                .checkAdminOrHasPermissionInScope(USER_ID, SCOPE_ID, scopeType.name(), "RECEIPT_MANAGE");

        assertForbidden(() -> policy.requireManage(USER_ID, scopeType, SCOPE_ID));
    }

    @Test
    @DisplayName("PLATFORM・null の scope は判定へ回さず 403 COMMON_002（テナント API では扱えない）")
    void platformAndNullScopeAreForbidden() {
        assertForbidden(() -> policy.requireManage(USER_ID, ReceiptScopeType.PLATFORM, 0L));
        assertForbidden(() -> policy.requireManage(USER_ID, null, SCOPE_ID));
        verifyNoInteractions(accessControlService);
    }

    @Test
    @DisplayName("静的版 requireManage（ReceiptService 用）も同じ判定で、渡された AccessControlService を使う")
    void staticRequireManage() {
        AccessControlService other = mock(AccessControlService.class);
        doThrow(new BusinessException(CommonErrorCode.COMMON_002)).when(other)
                .checkAdminOrHasPermissionInScope(USER_ID, SCOPE_ID, "TEAM", "RECEIPT_MANAGE");
        assertForbidden(() -> ReceiptManageAccessGuard.requireManage(other, USER_ID, ReceiptScopeType.TEAM, SCOPE_ID));

        assertThatCode(() -> ReceiptManageAccessGuard.requireManage(other, USER_ID, ReceiptScopeType.ORGANIZATION, SCOPE_ID))
                .doesNotThrowAnyException();
        verify(other).checkAdminOrHasPermissionInScope(USER_ID, SCOPE_ID, "ORGANIZATION", "RECEIPT_MANAGE");
        assertForbidden(() -> ReceiptManageAccessGuard.requireManage(other, USER_ID, ReceiptScopeType.PLATFORM, 0L));
        verifyNoInteractions(accessControlService);
    }

    @Nested
    @DisplayName("管理用の詳細・PDF（ReceiptManagementReadFacade）")
    class ReadFacade {

        @Mock private ReceiptService receiptService;
        @Mock private ReceiptManageAccessGuard accessPolicy;

        private ReceiptManagementReadFacade facade() {
            return new ReceiptManagementReadFacade(receiptService, accessPolicy);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = ReceiptScopeType.class, names = {"TEAM", "ORGANIZATION"})
        @DisplayName("権限がなければ領収書を引く前に 403（不在 ID でも実在 ID と同じ応答。存在を漏らさない）")
        void deniedBeforeLookup(ReceiptScopeType scopeType) {
            doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .when(accessPolicy).requireManage(USER_ID, scopeType, SCOPE_ID);

            assertForbidden(() -> facade().getReceipt(scopeType, SCOPE_ID, RECEIPT_ID, USER_ID));
            assertForbidden(() -> facade().getReceiptPdf(scopeType, SCOPE_ID, RECEIPT_ID, USER_ID, ReceiptArchiveKind.ORIGINAL));
            verifyNoInteractions(receiptService);
        }

        @Test
        @DisplayName("一覧は認可後に検索し、拒否時は検索しない")
        void listRequiresAccessBeforeSearch() {
            facade().listReceipts(ReceiptScopeType.TEAM, SCOPE_ID, 0, 20, USER_ID,
                    "合成名", null, null, null, null, null);
            InOrder order = inOrder(accessPolicy, receiptService);
            order.verify(accessPolicy).requireManage(USER_ID, ReceiptScopeType.TEAM, SCOPE_ID);
            order.verify(receiptService).searchReceipts(ReceiptScopeType.TEAM, SCOPE_ID, 0, 20,
                    "合成名", null, null, null, null, null);
            org.mockito.Mockito.clearInvocations(receiptService, accessPolicy);
            doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .when(accessPolicy).requireManage(USER_ID, ReceiptScopeType.TEAM, SCOPE_ID);
            assertForbidden(() -> facade().listReceipts(ReceiptScopeType.TEAM, SCOPE_ID, 0, 20, USER_ID,
                    "合成名", null, null, null, null, null));
            verifyNoInteractions(receiptService);
        }

        @Test
        @DisplayName("権限があれば入力 scope で判定 → scope 照合（不在・不一致は 404 RECEIPT_002）→ 本文の順に進む")
        void allowedThenResolve() {
            given(receiptService.resolveManagementReadScope(ReceiptScopeType.TEAM, SCOPE_ID, RECEIPT_ID))
                    .willReturn(new ReceiptService.ReceiptReadScope(ReceiptScopeType.TEAM, SCOPE_ID));

            facade().getReceipt(ReceiptScopeType.TEAM, SCOPE_ID, RECEIPT_ID, USER_ID);

            InOrder order = inOrder(accessPolicy, receiptService);
            order.verify(accessPolicy).requireManage(USER_ID, ReceiptScopeType.TEAM, SCOPE_ID);
            order.verify(receiptService).resolveManagementReadScope(ReceiptScopeType.TEAM, SCOPE_ID, RECEIPT_ID);
            order.verify(receiptService).getReceipt(ReceiptScopeType.TEAM, SCOPE_ID, RECEIPT_ID);
        }

        @Test
        @DisplayName("権限ありの者の不在 ID は 404 RECEIPT_002 で、PDF を生成しない")
        void allowedButMissing() {
            given(receiptService.resolveManagementReadScope(ReceiptScopeType.ORGANIZATION, SCOPE_ID, RECEIPT_ID))
                    .willThrow(new BusinessException(ReceiptErrorCode.RECEIPT_NOT_FOUND));

            assertThatThrownBy(() -> facade().getReceiptPdf(
                    ReceiptScopeType.ORGANIZATION, SCOPE_ID, RECEIPT_ID, USER_ID, null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ReceiptErrorCode.RECEIPT_NOT_FOUND);
            verify(receiptService, never()).getReceiptPdf(any(), anyLong(), anyLong(), any());
        }
    }

    private static void assertForbidden(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(CommonErrorCode.COMMON_002);
    }
}
