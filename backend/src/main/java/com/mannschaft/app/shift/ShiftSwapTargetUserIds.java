package com.mannschaft.app.shift;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code shift_swap_requests.target_user_ids}（JSON 配列）の解析の唯一の定義（CMP-261223-1753）。
 *
 * <p>承諾資格の判定（{@code ShiftSwapService}）と応答（{@link ShiftMapper}）が同じ解釈を使う。</p>
 */
@Slf4j
public final class ShiftSwapTargetUserIds {

    private ShiftSwapTargetUserIds() {
    }

    /**
     * JSON 配列文字列を指名されたユーザー ID のリストへ変換する。
     *
     * <p>受け付けるのは JSON の整数リテラル（long の範囲内）の配列だけで、null 要素は除く。
     * それ以外の要素（小数・指数表記・文字列・真偽値・配列・オブジェクト・範囲外）が1つでもある配列、
     * 配列でない値、JSON として壊れた値は、全体を「誰も指名されていない」（空リスト）とする。
     * 型変換（例: 123.9 の切り捨て）で指名していない人を指名扱いにしないため。</p>
     *
     * @param objectMapper JSON の読み取りに使う ObjectMapper
     * @param json         JSON 配列文字列（null 可）
     * @return ユーザー ID リスト（null・空白・壊れた値は空リスト）
     */
    public static List<Long> parse(ObjectMapper objectMapper, String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        JsonNode root;
        try {
            root = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(json);
        } catch (JsonProcessingException e) {
            log.warn("targetUserIds の JSON 解析に失敗しました: {}", e.getMessage());
            return List.of();
        }
        if (!root.isArray()) {
            log.warn("targetUserIds が JSON 配列ではありません: json={}", json);
            return List.of();
        }
        List<Long> userIds = new ArrayList<>(root.size());
        for (JsonNode element : root) {
            if (element.isNull()) {
                continue;
            }
            if (!element.isIntegralNumber() || !element.canConvertToLong()) {
                log.warn("targetUserIds に整数以外の要素があります: json={}", json);
                return List.of();
            }
            userIds.add(element.longValue());
        }
        return List.copyOf(userIds);
    }
}
