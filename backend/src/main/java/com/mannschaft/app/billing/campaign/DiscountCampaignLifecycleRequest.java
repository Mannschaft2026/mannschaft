package com.mannschaft.app.billing.campaign;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;

/** 公開・停止に必要な期待版と操作キー。 */
public record DiscountCampaignLifecycleRequest(@NotNull @Min(0) Long expectedVersion,
                                               @NotNull UUID idempotencyKey) { }
