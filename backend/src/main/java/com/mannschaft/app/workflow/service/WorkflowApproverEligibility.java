package com.mannschaft.app.workflow.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.workflow.WorkflowScopes;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * 承認ステップの承認者の指定（{@code approver_user_ids}）の読み取りと、承認者になれるかの判定（CMP-261226-0021）。
 * テンプレートの保存時と、画面からの提出時で同じ基準を使う。
 */
@Component
@RequiredArgsConstructor
public class WorkflowApproverEligibility {

    private static final ObjectReader JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build().readerFor(JsonNode.class);

    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 承認者 ID の JSON 配列を読む。
     *
     * @param json 正の整数の JSON 配列の文字列
     * @return 記載順の ID（重複も残す）。null・空配列・配列でない・整数以外を含むときは空リスト
     */
    public static List<Long> parseUserIds(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        JsonNode root;
        try {
            root = JSON.readValue(json);
        } catch (JsonProcessingException e) {
            return List.of(); // JSON でない入力は「承認者の指定なし」と同じ扱い（呼び出し側が拒む）
        }
        if (root == null || !root.isArray()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>();
        for (JsonNode element : root) {
            if (!element.isIntegralNumber() || !element.canConvertToLong() || element.longValue() <= 0) {
                return List.of();
            }
            ids.add(element.longValue());
        }
        return ids;
    }

    /**
     * 指定の利用者のうち、このスコープの申請を承認できる（承認判断の可視判定を通れる）人だけを返す。
     * 照会の本数は人数に依らない。
     */
    public Set<Long> filterEligible(String scopeType, Long scopeId, Collection<Long> userIds) {
        return scopeContentAccessGate.filterActiveContentReadersOrAdmins(
                scopeId, WorkflowScopes.canonical(scopeType), userIds);
    }
}
