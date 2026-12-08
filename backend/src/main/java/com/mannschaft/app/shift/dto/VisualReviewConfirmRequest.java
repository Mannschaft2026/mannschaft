package com.mannschaft.app.shift.dto;

import jakarta.validation.constraints.Size;

/**
 * 目視確認リクエストDTO。
 *
 * @param note 確認備考（任意）
 */
public record VisualReviewConfirmRequest(
        @Size(max = 500) String note
) {}
