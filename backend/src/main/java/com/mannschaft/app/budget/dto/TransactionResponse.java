package com.mannschaft.app.budget.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 取引レスポンス。
 */
public record TransactionResponse(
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
        String approvalStatus,
        UserSummary createdBy,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
