package com.mannschaft.app.gdpr.event;

/**
 * 退会30日後の強匿名化リスナー（非同期）が失敗したことを表す。監査ログ記録の起点
 * （{@link AccountPurgeFailureAuditListener}）。メッセージは SQL・個人情報を含みうるため型名だけを運ぶ。
 *
 * @param userId         退会者
 * @param domainName     失敗したドメインキー
 * @param exceptionClass 失敗の例外クラス名
 */
public record AccountPurgeDomainFailedEvent(Long userId, String domainName, String exceptionClass) {
}
