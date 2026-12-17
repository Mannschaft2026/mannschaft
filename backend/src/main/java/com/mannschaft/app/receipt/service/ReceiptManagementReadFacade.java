package com.mannschaft.app.receipt.service;

import com.mannschaft.app.receipt.ReceiptArchiveKind;
import com.mannschaft.app.receipt.ReceiptScopeType;
import com.mannschaft.app.receipt.dto.ReceiptResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 管理用領収書詳細/PDFの認可入口。認可を業務TXの外で行うためTransactionalを付けない。
 *
 * <p>CMP-261208-1107: TEAM・ORGANIZATION とも「ADMIN、または RECEIPT_MANAGE を委譲された DEPUTY_ADMIN」だけに許す
 * （{@link ReceiptManageAccessGuard}）。順序は ①入力 scope で権限を判定（権限のない者には不在 ID も実在 ID と同じ 403）→
 * ②自ドメインで ID と入力 scope を照合（不在・不一致は 404 RECEIPT_002）→ ③業務 TX で再取得。
 * 本人用 ReceiptMyService には介入しない。</p>
 */
@Service
@RequiredArgsConstructor
public class ReceiptManagementReadFacade {

    private final ReceiptService receiptService;
    private final ReceiptManageAccessGuard receiptManageAccessGuard;

    /** 領収書の管理者に領収書詳細を返す。 */
    public ReceiptResponse getReceipt(ReceiptScopeType scopeType, Long scopeId, Long receiptId, Long actorUserId) {
        requireReadAccess(scopeType, scopeId, receiptId, actorUserId);
        return receiptService.getReceipt(scopeType, scopeId, receiptId);
    }

    /** 認可後にPDFの業務TXへ入り、保存済み原本または生成した原本を返す。 */
    public byte[] getReceiptPdf(ReceiptScopeType scopeType, Long scopeId, Long receiptId, Long actorUserId,
                               ReceiptArchiveKind kind) {
        requireReadAccess(scopeType, scopeId, receiptId, actorUserId);
        return receiptService.getReceiptPdf(scopeType, scopeId, receiptId, kind);
    }

    private void requireReadAccess(ReceiptScopeType scopeType, Long scopeId, Long receiptId, Long actorUserId) {
        // 対象を引く前に入力 scope で判定する（存在オラクルを作らない）。
        receiptManageAccessGuard.requireManage(actorUserId, scopeType, scopeId);
        // 入力 scope と領収書の一致を確認する（不在・他 scope の ID は 404 RECEIPT_002）。
        receiptService.resolveManagementReadScope(scopeType, scopeId, receiptId);
    }
}
