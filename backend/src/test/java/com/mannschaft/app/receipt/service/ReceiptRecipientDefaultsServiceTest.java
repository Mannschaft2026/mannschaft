package com.mannschaft.app.receipt.service;

import com.mannschaft.app.auth.service.UserOperationRunner;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.receipt.ReceiptScopeType;
import com.mannschaft.app.receipt.repository.ReceiptRecipientDefaultsRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import java.util.Optional;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ReceiptRecipientDefaultsServiceTest {
    @Mock AccessControlService access;
    @Mock ScopeContentAccessGate scopeContentAccessGate;
    @Mock UserOperationRunner users;
    @Mock NameResolverService names;
    @Mock ReceiptRecipientDefaultsRepository defaults;
    @InjectMocks ReceiptRecipientDefaultsService service;

    @Test void 初回は表示名だけを返す() {
        when(users.withActiveUser(eq(2L), any())).thenAnswer(inv -> ((java.util.function.Supplier<?>) inv.getArgument(1)).get());
        when(access.isActiveUser(2L)).thenReturn(true);
        when(scopeContentAccessGate.isMemberForWrite(2L, 3L, "TEAM")).thenReturn(true);
        when(defaults.findByScopeTypeAndScopeIdAndRecipientUserId(ReceiptScopeType.TEAM, 3L, 2L)).thenReturn(Optional.empty());
        when(names.resolveUserDisplayName(2L)).thenReturn("受領者");
        var result = service.getDefaults(ReceiptScopeType.TEAM, 3L, 1L, 2L);
        assertThat(result.recipientName()).isEqualTo("受領者");
        assertThat(result.recipientPostalCode()).isNull();
        assertThat(result.recipientAddress()).isNull();
        verify(access).checkAdminOrHasPermissionInScope(1L, 3L, "TEAM", "RECEIPT_MANAGE");
    }

    @Test void 非所属は記憶を読まない() {
        when(users.withActiveUser(eq(2L), any())).thenAnswer(inv -> ((java.util.function.Supplier<?>) inv.getArgument(1)).get());
        when(access.isActiveUser(2L)).thenReturn(true);
        assertThatThrownBy(() -> service.getDefaults(ReceiptScopeType.TEAM, 3L, 1L, 2L)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(defaults, names);
    }
    @Test void 退会済みは所属を照会せず候補を返さない() {
        when(users.withActiveUser(eq(2L), any())).thenAnswer(inv -> ((java.util.function.Supplier<?>) inv.getArgument(1)).get());
        assertThatThrownBy(() -> service.getDefaults(ReceiptScopeType.TEAM, 3L, 1L, 2L)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(scopeContentAccessGate, defaults, names);
    }

    @Test void 組織の所属確認には入力スコープを渡す() {
        when(access.isActiveUser(2L)).thenReturn(true);
        when(scopeContentAccessGate.isMemberForWrite(2L, 3L, "ORGANIZATION")).thenReturn(true);
        service.requireRecipient(ReceiptScopeType.ORGANIZATION, 3L, 2L);
        verify(scopeContentAccessGate).isMemberForWrite(2L, 3L, "ORGANIZATION");
    }

}
