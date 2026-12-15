package com.mannschaft.app.receipt.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.UUID;

public record ManualIssueReceiptRequest(
        @NotNull UUID requestId,
        @NotNull Long recipientUserId,
        @Size(max = 200) String recipientName,
        @Size(max = 10) String recipientPostalCode,
        @Size(max = 500) String recipientAddress,
        @Size(max = 500) String description,
        @NotNull BigDecimal amount) { }
