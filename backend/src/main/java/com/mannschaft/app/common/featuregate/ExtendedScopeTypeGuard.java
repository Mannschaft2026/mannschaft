package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Set;

/**
 * 範囲内の汎用 API が受け取る {@code scopeType} が範囲外のスコープ種別だった場合に、閉鎖中は 403
 * {@code FEATURE_GATE_001} で拒否する<b>唯一の判定部品</b>（戦役 CMP-261201-2347 陣 A3-5。範囲外 ScopeType の裏口閉鎖）。
 *
 * <h2>何を塞ぐか</h2>
 * <p>範囲外の Controller は {@code @RequireFeature} で閉じている（A1）。しかし範囲内の掲示板・タイムライン・
 * アクティビティ等は {@code scopeType} をパラメータに取る汎用 API で、値に {@code VILLAGE}・{@code TOURNAMENT}・
 * {@code COMMITTEE} 等を渡すと範囲外の中身を読み書きできてしまう。閉鎖中はその値を本部品で拒否する。</p>
 *
 * <h2>入口は 3 箇所に集約する（各 EP に if を散らさない）</h2>
 * <ul>
 *   <li>{@link ExtendedScopeTypeInterceptor}: パス変数 {@code scopeType}・クエリ {@code scopeType} / {@code scope_type}</li>
 *   <li>{@link ExtendedScopeTypeBodyAdvice}: リクエストボディの {@code scopeType} プロパティ</li>
 *   <li>データ側の逆引き（スレッド ID から引いたスレッドのスコープ等）は {@link #requireInScope(Object)} を直接呼ぶ</li>
 * </ul>
 * <p>集約系（横断一覧）は拒否ではなく範囲外スコープを除外する（{@code TimelinePostService#getMyFeed}）。</p>
 *
 * <h2>範囲外とみなす値</h2>
 * <p>{@link #OUT_OF_SCOPE}（正規化後に比較。大文字小文字・ハイフン・複数形を吸収）。範囲内のスコープ種別
 * （TEAM / ORGANIZATION / PERSONAL / PUBLIC / FRIEND_* 等）は何があっても拒否しない。判定は
 * {@link ExtendedScopeGate} と同じ閉鎖キーで、開放中は一切拒否しない。</p>
 */
@Component
@RequiredArgsConstructor
public class ExtendedScopeTypeGuard {

    /** 範囲外のスコープ種別（正規化後: 大文字・アンダースコア区切り）。複数形（パス用）も含める。 */
    public static final Set<String> OUT_OF_SCOPE = Set.of(
            "VILLAGE", "VILLAGES",
            "TOURNAMENT", "TOURNAMENTS",
            "TOURNAMENT_DIVISION", "TOURNAMENT_DIVISIONS",
            "COMMITTEE", "COMMITTEES",
            // 告知の配信元（AnnouncementScopeType）。広告は範囲外パッケージ
            "ADVERTISER_AD",
            // チャットのチャンネル種別（ChannelType）のうち範囲外パッケージ（村・イベント・大会）に属するもの
            "VILLAGE_LOBBY", "EVENT_CHAT", "TOURNAMENT_CHAT", "TOURNAMENT_DIVISION_CHAT",
            // 翻訳の原文種別（TranslationSourceType）のうち範囲外パッケージ（knowledgebase）を指すもの（陣 A3-5b）
            "KNOWLEDGE_BASE");

    private final ExtendedScopeGate extendedScopeGate;

    /** 値が範囲外のスコープ種別か（閉鎖状態は見ない）。null・空は false。 */
    public static boolean isOutOfScopeType(Object scopeType) {
        if (scopeType == null) {
            return false;
        }
        String raw = scopeType instanceof Enum<?> e ? e.name() : scopeType.toString();
        String normalized = raw.trim().replace('-', '_').toUpperCase(Locale.ROOT);
        return OUT_OF_SCOPE.contains(normalized);
    }

    /**
     * 閉鎖中に範囲外のスコープ種別が渡されたら 403 {@code FEATURE_GATE_001} を投げる。
     *
     * @param scopeType 文字列または列挙。null・範囲内の値・開放中は何もしない
     * @throws BusinessException 閉鎖中かつ範囲外のスコープ種別のとき
     */
    public void requireInScope(Object scopeType) {
        if (isOutOfScopeType(scopeType) && extendedScopeGate.isClosed()) {
            throw new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001);
        }
    }

    /**
     * 列挙のうち範囲外の定数の集合を返す（閉鎖中だけ。開放中は空）。一覧の除外条件（{@code NOT IN}）に使う（陣 A3-5b）。
     *
     * @param type スコープ種別・原文種別などの列挙
     * @return 閉鎖中なら範囲外の定数、開放中なら空集合（呼び出し側は空なら従来の照会を使う）
     */
    public <E extends Enum<E>> Set<E> closedConstantsOf(Class<E> type) {
        java.util.EnumSet<E> closed = java.util.EnumSet.noneOf(type);
        if (!shouldExcludeOutOfScope()) {
            return closed;
        }
        for (E constant : type.getEnumConstants()) {
            if (isOutOfScopeType(constant)) {
                closed.add(constant);
            }
        }
        return closed;
    }

    /** 範囲外のスコープ種別を集約から除外すべきか（閉鎖中なら true）。 */
    public boolean shouldExcludeOutOfScope() {
        return extendedScopeGate.isClosed();
    }
}
