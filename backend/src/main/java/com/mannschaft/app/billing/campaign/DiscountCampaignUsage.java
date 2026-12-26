package com.mannschaft.app.billing.campaign;

import java.time.Instant;
import java.util.UUID;

/** 運営向けの購入状況。決済手段やコードは含まない。 */
public record DiscountCampaignUsage(UUID id, UUID revisionId, String scopeKind, Long scopeId,
                                    String productKind, String productKey, String status,
                                    String currency, long expectedAmount, Instant createdAt) { }
