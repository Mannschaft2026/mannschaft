package com.mannschaft.app.succession.dto;

import java.util.UUID;

/**
 * 居住者の見守り同意（MONITORING_CONSENT 誓約）の状態。他ドメインへ渡す最小限の値。
 *
 * @param activeCovenantId 有効な（撤回されていない）誓約の ID。無ければ null
 * @param revoked          有効な誓約が無く、撤回済みの誓約があれば true。誓約の記録が 1 件も無ければ false
 */
public record MonitoringConsentState(UUID activeCovenantId, boolean revoked) {
}
