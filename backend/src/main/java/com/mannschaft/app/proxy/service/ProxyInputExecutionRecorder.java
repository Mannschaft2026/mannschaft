package com.mannschaft.app.proxy.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.proxy.ProxyAuditEventTypes;
import com.mannschaft.app.proxy.ProxyInputContext;
import com.mannschaft.app.proxy.service.ProxyInputRecordWriter.ProxyInputRecordCommand;
import com.mannschaft.app.proxy.service.ProxyInputRecordWriter.ProxyInputRecordResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 代理入力の実行を記録する proxy ドメインの公開窓口（F14.1・CMP-261124-2329）。
 *
 * <p>他ドメインは代理入力の業務行を自ドメインのトランザクションで確定させた後、本クラスを呼ぶ。
 * 本クラスは {@code @Transactional} を持たない（付けると proxy の入口から auth の監査 Repository へ届き、
 * D-3T の新規違反になる）。次の 2 つを順に行う。</p>
 * <ol>
 *   <li>{@code proxy_input_records} を proxy ドメインの短いトランザクション（{@link ProxyInputRecordWriter}）で保存する。
 *       失敗は例外で呼び出し元へ返し、呼び出し元が業務行を補償（取り消し）する。</li>
 *   <li>{@code audit_logs} に {@code PROXY_INPUT_EXECUTED} を同期で記録する（{@link AuditLogService#recordSync}）。
 *       metadata に {@code source=PROXY_INPUT_RECORD}・{@code source_id=記録 ID} を載せ、
 *       {@link AuditLogService#findBySourceAndSourceId} で代理記録から監査ログを引けるようにする。
 *       監査の書き込み失敗は既存の監査基盤どおりログに残して業務を止めない。
 *       記録が既にあった（冪等で再利用した）ときは監査を二重に残さない。</li>
 * </ol>
 *
 * <p>F14.1 の当初設計は「業務行・代理記録・監査ログを単一トランザクション」だったが、3 つは別ドメイン
 * （業務ドメイン・proxy・auth）の表であり、1 つの {@code @Transactional} でまたぐことは
 * CLAUDE.md DB 設計の原則 #5（D-3 / D-3T）に反する。そのため各ドメインの短いトランザクションを順に呼び、
 * 代理記録の失敗は呼び出し元の補償で業務行を取り消す形にしている。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProxyInputExecutionRecorder {

    /** 監査ログの metadata で代理記録を指す {@code source} の値。 */
    public static final String AUDIT_SOURCE = "PROXY_INPUT_RECORD";

    private final ProxyInputContext proxyInputContext;
    private final ProxyInputRecordWriter proxyInputRecordWriter;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;

    /**
     * 現在の代理入力（{@link ProxyInputContext}）の実行を記録する。
     *
     * @param featureScope     同意書の機能スコープ名（例 {@code PARKING_APPLICATION}）
     * @param targetEntityType 代理で作った業務行の種別（例 {@code PARKING_SUBLEASE_APPLICATION}）
     * @param targetEntityId   代理で作った業務行の ID
     * @param teamId           監査ログのチーム文脈（チームスコープでなければ null）
     * @return 代理入力記録の ID
     * @throws IllegalStateException 代理入力モードでないとき（呼び出し側の分岐漏れ）
     */
    public Long recordExecution(String featureScope, String targetEntityType, Long targetEntityId, Long teamId) {
        if (!proxyInputContext.isProxy()) {
            throw new IllegalStateException("代理入力モードでないのに代理入力の実行記録が呼ばれました");
        }
        Long proxyUserId = SecurityUtils.getCurrentUserIdOrNull();
        ProxyInputRecordResult result = proxyInputRecordWriter.record(new ProxyInputRecordCommand(
                proxyInputContext.getConsentId(),
                proxyInputContext.getSubjectUserId(),
                proxyUserId,
                featureScope,
                targetEntityType,
                targetEntityId,
                proxyInputContext.getInputSource(),
                proxyInputContext.getOriginalStorageLocation()));
        if (result.created()) {
            auditLogService.recordSync(
                    ProxyAuditEventTypes.PROXY_INPUT_EXECUTED,
                    proxyUserId,
                    proxyInputContext.getSubjectUserId(),
                    teamId,
                    proxyInputContext.getConsentOrganizationId(),
                    null, null, null,
                    buildMetadata(result.recordId(), featureScope, targetEntityType, targetEntityId));
        }
        return result.recordId();
    }

    private String buildMetadata(Long recordId, String featureScope, String targetEntityType, Long targetEntityId) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("source", AUDIT_SOURCE);
        metadata.put("source_id", recordId);
        metadata.put("proxy_input_consent_id", proxyInputContext.getConsentId());
        metadata.put("feature_scope", featureScope);
        metadata.put("target_entity_type", targetEntityType);
        metadata.put("target_entity_id", targetEntityId);
        metadata.put("input_source", proxyInputContext.getInputSource());
        try {
            return objectMapper.writeValueAsString(metadata);
        } catch (JsonProcessingException e) {
            // Map<String, 基本型> の直列化は失敗し得ない。起きたら実装の誤りなので握りつぶさず返す。
            throw new IllegalStateException("代理入力監査の metadata を直列化できません", e);
        }
    }
}
