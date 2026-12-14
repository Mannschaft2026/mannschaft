package com.mannschaft.app.receipt.dto;

import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;

class ManualIssueReceiptRequestValidationTest {
    @Test void 文字数上限と必須項目を検証する() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            var valid = new ManualIssueReceiptRequest(UUID.randomUUID(), 1L, "名".repeat(200), "1".repeat(10), "住".repeat(500), "但".repeat(500), BigDecimal.ONE);
            assertThat(validator.validate(valid)).isEmpty();
            var invalid = new ManualIssueReceiptRequest(null, null, "名".repeat(201), "1".repeat(11), "住".repeat(501), "但".repeat(501), null);
            assertThat(validator.validate(invalid)).hasSize(7);
        }
    }
}
