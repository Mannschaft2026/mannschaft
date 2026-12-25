package com.mannschaft.app.budget.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 取引詳細レスポンス。添付ファイル・メモ等を含む。
 */
public record TransactionDetailResponse(
        Long id,
        Long fiscalYearId,
        Long categoryId,
        String categoryName,
        String transactionType,
        /* 締め後訂正の差額仕訳は、予算管理者でない閲覧者には null（CMP-261224-1312） */
        @Schema(types = {"number", "null"})
        BigDecimal amount,
        LocalDate transactionDate,
        String description,
        String paymentMethod,
        String reference,
        String memo,
        String approvalStatus,
        Long reversedTransactionId,
        UserSummary createdBy,
        UserSummary approvedBy,
        List<AttachmentResponse> attachments,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
