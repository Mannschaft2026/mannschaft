package com.mannschaft.app.shift.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 時給設定作成リクエストDTO。
 */
@Getter
@RequiredArgsConstructor
public class CreateHourlyRateRequest {

    @NotNull
    private final Long userId;

    @NotNull
    @Positive
    // 上限 100,000 円/時。桁の打ち間違いが給与概算に入るのと、DECIMAL(10,2) の桁あふれ（500）を入力段階で防ぐ。
    // 既存の超過行は読み取り・計算とも元の額のまま扱う。
    @DecimalMax(value = "100000", message = "{shift.validation.hourly_rate_max}")
    private final BigDecimal hourlyRate;

    @NotNull
    private final LocalDate effectiveFrom;
}
