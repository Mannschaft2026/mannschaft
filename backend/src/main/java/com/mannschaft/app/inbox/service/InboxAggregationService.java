package com.mannschaft.app.inbox.service;

import com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard;
import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.inbox.InboxPriority;
import com.mannschaft.app.inbox.InboxSourceType;
import com.mannschaft.app.inbox.InboxState;
import com.mannschaft.app.inbox.dto.InboxItemDto;
import com.mannschaft.app.inbox.dto.InboxItemRef;
import com.mannschaft.app.inbox.dto.InboxPageResponse;
import com.mannschaft.app.inbox.dto.InboxSummaryResponse;
import com.mannschaft.app.inbox.InboxLabelSuggestion;
import com.mannschaft.app.inbox.dto.LabelDto;
import com.mannschaft.app.inbox.dto.SuggestedLabelDto;
import com.mannschaft.app.inbox.entity.InboxItemStateEntity;
import com.mannschaft.app.inbox.entity.InboxLabelLinkEntity;
import com.mannschaft.app.inbox.entity.NotificationLabelEntity;
import com.mannschaft.app.inbox.repository.InboxItemStateRepository;
import com.mannschaft.app.inbox.repository.InboxLabelLinkRepository;
import com.mannschaft.app.inbox.repository.NotificationLabelRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

/**
 * F04.11 統合通知インボックス：集約サービス。
 *
 * <p>各ソースの項目を集約し、triage 状態・ラベルのオーバーレイを<b>まとめ取り</b>して被せる。
 * 設計書: 03_business_logic.md §1・§4。</p>
 *
 * <p><b>2 段で読む（CMP-270101-0901）</b>: 状態・種類・優先度・ラベルの絞り込みは名寄せの後でしかできないので、新しい N 件だけを
 * 取ってから絞ると、絞り込みに当たる古い項目が黙って消える（新しい 40 件を保管すると受信箱が 0 件になる等）。
 * 1 段目で見える項目すべてを判定に要る列だけで読み（{@link InboxItemRow}）、状態の突き合わせ → 閉鎖中の除外 → 名寄せ →
 * 絞り込み → 並べ替え → ページの切り出しまで行う。2 段目で、そのページのカードだけ題名・本文・行き先・ラベルを読む。
 * サマリ（全画面のヘッダーから定期的に呼ばれる）と名寄せの索引は 1 段目だけで作る。</p>
 *
 * <p><b>SQL の本数</b>: 1 段目はソースごとに定数本、状態・ラベルは出現した ID を 1000 件ずつの IN 句で引く
 * （項目 1 件ごとには引かない）。</p>
 */
@Slf4j
@Service
public class InboxAggregationService {

    private final List<InboxSourceAdapter> sourceAdapters;
    private final InboxItemStateRepository itemStateRepository;
    private final InboxLabelLinkRepository labelLinkRepository;
    private final NotificationLabelRepository labelRepository;
    private final InboxLabelSuggestionRules suggestionRules;
    /** 先行リリース（戦役 CMP-261201-2347 陣 A3-5b）: 閉鎖中は範囲外スコープ（委員会）の項目を受信箱から外す。 */
    private final ExtendedScopeTypeGuard extendedScopeTypeGuard;

    /** ソース種別ごとに読む最大件数（お知らせは全スコープの合計）。異常な件数からメモリを守る安全弁で、超えたら応答で知らせる。 */
    private final int maxItemsPerSource;

    public InboxAggregationService(
            List<InboxSourceAdapter> sourceAdapters,
            InboxItemStateRepository itemStateRepository,
            InboxLabelLinkRepository labelLinkRepository,
            NotificationLabelRepository labelRepository,
            InboxLabelSuggestionRules suggestionRules,
            ExtendedScopeTypeGuard extendedScopeTypeGuard,
            @Value("${mannschaft.inbox.max-items-per-source:20000}") int maxItemsPerSource) {
        this.sourceAdapters = sourceAdapters;
        this.itemStateRepository = itemStateRepository;
        this.labelLinkRepository = labelLinkRepository;
        this.labelRepository = labelRepository;
        this.suggestionRules = suggestionRules;
        this.extendedScopeTypeGuard = extendedScopeTypeGuard;
        this.maxItemsPerSource = maxItemsPerSource;
    }

    /** 1 段目の生の行。 */
    private record RawRows(List<InboxItemRow> rows, boolean truncated) {
    }

    /** 名寄せ済みのカード（畳んでいなければ {@code members} は代表 1 件）。 */
    private record Card(InboxItemRow representative, InboxState state, List<InboxItemRef> members) {
    }

    /**
     * インボックス一覧を集約取得する（フィルタ・ページング）。
     *
     * @throws com.mannschaft.app.common.BusinessException page・size が不正（400）
     */
    public InboxPageResponse getInbox(
            Long userId,
            String stateFilter,
            List<InboxPriority> priorities,
            List<InboxSourceType> sourceTypes,
            UUID labelId,
            int page,
            int size) {

        long offset = PageRequests.offsetRejectingLargeSize(page, size);

        // 1 段目: 見える項目すべてを判定し、絞り込んで並べ替える
        RawRows raw = collectRows(userId);
        Map<InboxItemRef, InboxItemStateEntity> states = fetchStates(userId, raw.rows());
        Set<InboxItemRef> labeled = labelId == null ? null : findLabeledRefs(userId, labelId);
        List<Card> filtered = fold(raw.rows(), states).stream()
                .filter(card -> matchesState(card.state(), stateFilter))
                .filter(card -> matchesSourceTypes(card, sourceTypes))
                .filter(card -> priorities == null || priorities.isEmpty()
                        || priorities.contains(card.representative().priority()))
                .filter(card -> labeled == null || card.members().stream().anyMatch(labeled::contains))
                .sorted(Comparator.comparing(Card::representative, ITEM_ORDER))
                .toList();

        // 2 段目: このページのカードだけ中身を読む
        int from = (int) Math.min(offset, filtered.size());
        int to = Math.min(from + size, filtered.size());
        List<InboxItemDto> items = loadItems(userId, filtered.subList(from, to), states);
        return new InboxPageResponse(items, page, size, filtered.size(), to < filtered.size(), raw.truncated());
    }

    /**
     * 状態別・緊急度別・種類別の件数サマリを取得する（タブ/バッジ用）。1 段目だけで数え、題名・本文・ラベルは読まない。
     */
    public InboxSummaryResponse getSummary(Long userId) {
        RawRows raw = collectRows(userId);

        Map<String, Long> byState = new LinkedHashMap<>();
        Map<String, Long> byPriority = new LinkedHashMap<>();
        Map<String, Long> bySourceType = new LinkedHashMap<>();
        for (Card card : fold(raw.rows(), fetchStates(userId, raw.rows()))) {
            byState.merge(card.state().name(), 1L, Long::sum);
            byPriority.merge(card.representative().priority().name(), 1L, Long::sum);
            // 種類別は、一覧の種類フィルタ（matchesSourceTypes）と同じく畳んだカードの中の種類で数える
            // （CMP-261002-1602: 代表の行の種類だけで数えると、代表が通知の行になった確認通知が 0 件になる）。
            card.members().stream().map(InboxItemRef::sourceType).distinct()
                    .forEach(type -> bySourceType.merge(type.name(), 1L, Long::sum));
        }
        return new InboxSummaryResponse(byState, byPriority, bySourceType, raw.truncated());
    }

    /**
     * 受信箱で 1 枚に畳まれる項目の索引を作る（スヌーズ用。CMP-261231-2120）。一覧の畳み込み（{@link #fold}）と
     * 同じ行・同じキーで組む。
     */
    public InboxFoldIndex buildFoldIndex(Long userId) {
        return new InboxFoldIndex(collectRows(userId).rows());
    }

    /**
     * 同じカードに畳まれる相手を返す（自分を除く。相手がいなければ空）。対象が取得の上限で索引に載っていないときは、
     * 担当アダプタで名寄せキーを 1 件だけ引いて照合する。
     */
    public List<InboxItemRef> companionsOf(Long userId, InboxFoldIndex index, InboxItemRef target) {
        if (index.contains(target)) {
            return index.companionsOf(target);
        }
        return sourceAdapters.stream()
                .filter(adapter -> adapter.sourceType() == target.sourceType())
                .findFirst()
                .flatMap(adapter -> adapter.canonicalRefOf(userId, target.sourceId()))
                .map(canonicalRef -> index.companionsOf(canonicalRef, target))
                .orElse(List.of());
    }

    // ─────────────────────────────────────────────────────────────────
    // 1 段目: 全件の判定
    // ─────────────────────────────────────────────────────────────────

    /** 1 本の IN 句に渡す最大件数。 */
    private static final int ID_CHUNK_SIZE = 1000;

    /**
     * ソート規則（<b>完全な全順序</b>・Phase3 ③）: priority DESC（URGENT が先頭）→ occurredAt DESC（新しい順）
     * → sourceType 名 → sourceId のタイブレーク。
     *
     * <p>同 priority・同 occurredAt の同着を sourceType/sourceId で決定的に解消することで、ページ境界での
     * 重複/欠落（同着順序がリクエスト毎に揺れて隣接ページに項目が漏れる事故）を防ぐ。occurredAt は nullsLast（時刻なしは末尾）。</p>
     */
    private static final Comparator<InboxItemRow> ITEM_ORDER =
            Comparator.<InboxItemRow>comparingInt(row -> row.priority().ordinal())  // URGENT=0 が先頭
                    .thenComparing(InboxItemRow::occurredAt, Comparator.nullsLast(Comparator.reverseOrder()))
                    .thenComparing(row -> row.sourceType().name())   // タイブレーク1: ソース種別名（昇順）
                    .thenComparing(InboxItemRow::sourceId,
                            Comparator.nullsLast(Comparator.naturalOrder()));  // タイブレーク2: sourceId（昇順）

    /**
     * 名寄せの代表の選び方（CMP-261002-1602 AC1-9）: actionUrl が空（null・空白のみ）でない行を先に、
     * 同じ側の中では {@link #ITEM_ORDER}。
     */
    private static final Comparator<InboxItemRow> REPRESENTATIVE_ORDER =
            Comparator.<InboxItemRow>comparingInt(row -> row.hasActionUrl() ? 0 : 1)
                    .thenComparing(ITEM_ORDER);

    /** 各ソースの見える項目すべてを判定用の列だけで集める（閉鎖中の範囲外スコープは除く）。 */
    private RawRows collectRows(Long userId) {
        List<InboxItemRow> rows = new ArrayList<>();
        boolean truncated = false;
        for (InboxSourceAdapter adapter : sourceAdapters) {
            InboxSourceRows source = adapter.fetchRows(userId, maxItemsPerSource);
            rows.addAll(source.rows());
            if (source.truncated()) {
                truncated = true;
                log.warn("受信箱の項目が上限を超えたため、一部を読み込んでいません: userId={}, sourceType={}, max={}",
                        userId, adapter.sourceType(), maxItemsPerSource);
            }
        }
        // 閉鎖中は範囲外スコープ（委員会）の項目を除く（拒否ではなく除外。名寄せの前に外す。陣 A3-5b）
        if (extendedScopeTypeGuard.shouldExcludeOutOfScope()) {
            rows.removeIf(row -> row.scopeType() != null && ExtendedScopeTypeGuard.isOutOfScopeType(row.scopeType()));
        }
        return new RawRows(rows, truncated);
    }

    /** 出現した項目の triage 状態だけを取得する（無関係な過去の履歴は読まない）。 */
    private Map<InboxItemRef, InboxItemStateEntity> fetchStates(Long userId, List<InboxItemRow> rows) {
        Map<InboxItemRef, InboxItemStateEntity> states = new HashMap<>();
        forEachIdChunk(rows.stream().map(InboxItemRow::ref).toList(), (type, ids) ->
                itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(userId, type, ids).forEach(state ->
                        states.put(new InboxItemRef(state.getSourceType(), state.getSourceId()), state)));
        return states;
    }

    /** 指定ラベルが付いた項目（ラベルが無い・削除済みなら空）。 */
    private Set<InboxItemRef> findLabeledRefs(Long userId, UUID labelId) {
        if (labelRepository.findByIdIn(List.of(labelId)).isEmpty()) {
            return Set.of();
        }
        return labelLinkRepository.findByUserIdAndLabelId(userId, labelId).stream()
                .map(link -> new InboxItemRef(link.getSourceType(), link.getSourceId()))
                .collect(Collectors.toSet());
    }

    /** 種別ごとに ID を重複排除し、{@link #ID_CHUNK_SIZE} 件ずつ渡す。 */
    private static void forEachIdChunk(List<InboxItemRef> refs, BiConsumer<InboxSourceType, List<Long>> action) {
        Map<InboxSourceType, Set<Long>> idsByType = new EnumMap<>(InboxSourceType.class);
        for (InboxItemRef ref : refs) {
            idsByType.computeIfAbsent(ref.sourceType(), type -> new LinkedHashSet<>()).add(ref.sourceId());
        }
        idsByType.forEach((type, idSet) -> {
            List<Long> ids = new ArrayList<>(idSet);
            for (int from = 0; from < ids.size(); from += ID_CHUNK_SIZE) {
                action.accept(type, ids.subList(from, Math.min(from + ID_CHUNK_SIZE, ids.size())));
            }
        });
    }

    /**
     * {@code canonicalRef} で項目をグルーピングし、2 件以上のグループを 1 代表へ畳む（Phase 3 ① 名寄せ）。
     *
     * <p><b>誤突合の安全弁</b>: 畳むのは「正規化成功かつ同一 EntityRef（canonicalRef 一致）」のときのみ。
     * 正規化不能な項目は各アダプタが自分自身キー（{@code "{sourceType}:{sourceId}"} 等の固有値）を
     * canonicalRef に詰めているため、決して他項目と同一グループにならない（設計書 §8）。</p>
     *
     * <ul>
     *   <li><b>代表</b>: actionUrl が空でない行を優先し、その中で {@link #ITEM_ORDER} 最上位（priority 最優先・新着）。
     *       全員が空なら {@link #ITEM_ORDER} 最上位（CMP-261002-1602: 押しても行き先が無いカードを防ぐ）。</li>
     *   <li><b>members</b>: 全構成メンバーの {@code (sourceType, sourceId)}（重複排除・出現順。FE が一括操作で全員へ適用）。</li>
     *   <li><b>state</b>: 最も未処理側（UNREAD &gt; READ &gt; SNOOZED &gt; ARCHIVED を優先）。</li>
     * </ul>
     */
    private static List<Card> fold(List<InboxItemRow> rows, Map<InboxItemRef, InboxItemStateEntity> states) {
        LocalDateTime now = LocalDateTime.now();
        Map<String, List<InboxItemRow>> groups = new LinkedHashMap<>();
        for (InboxItemRow row : rows) {
            groups.computeIfAbsent(row.canonicalRef(), key -> new ArrayList<>(1)).add(row);
        }
        List<Card> cards = new ArrayList<>(groups.size());
        for (List<InboxItemRow> group : groups.values()) {
            InboxState state = group.stream().map(row -> resolveState(row, states.get(row.ref()), now))
                    .min(Comparator.comparingInt(InboxAggregationService::stateUnprocessedRank)).orElseThrow();
            cards.add(new Card(Collections.min(group, REPRESENTATIVE_ORDER), state,
                    group.stream().map(InboxItemRow::ref).distinct().toList()));
        }
        return cards;
    }

    /**
     * 状態の「未処理度」ランク（小さいほど未処理＝畳み込み時に優先する）。
     * UNREAD(0) &gt; READ(1) &gt; SNOOZED(2) &gt; ARCHIVED(3)。
     */
    private static int stateUnprocessedRank(InboxState state) {
        return switch (state) {
            case UNREAD -> 0;
            case READ -> 1;
            case SNOOZED -> 2;
            case ARCHIVED -> 3;
        };
    }

    /**
     * オーバーレイ＋ソース既読から最終状態を導出する（ARCHIVED &gt; SNOOZED &gt; READ &gt; UNREAD）。
     */
    private static InboxState resolveState(InboxItemRow row, InboxItemStateEntity overlay, LocalDateTime now) {
        if (overlay != null) {
            if (overlay.getArchivedAt() != null) {
                return InboxState.ARCHIVED;
            }
            if (overlay.getSnoozedUntil() != null && overlay.getSnoozedUntil().isAfter(now)) {
                return InboxState.SNOOZED;
            }
        }
        // オーバーレイなし or 期限切れスヌーズ → ソース既読を反映
        return row.read() ? InboxState.READ : InboxState.UNREAD;
    }

    /**
     * state クエリ（INBOX/SNOOZED/ARCHIVED/ALL）に対する項目の合致判定。
     */
    private static boolean matchesState(InboxState state, String stateFilter) {
        String f = stateFilter == null ? "INBOX" : stateFilter.toUpperCase();
        return switch (f) {
            case "ALL" -> true;
            case "ARCHIVED" -> state == InboxState.ARCHIVED;
            case "SNOOZED" -> state == InboxState.SNOOZED;
            // INBOX = 受信箱（アーカイブでもスヌーズ中でもない＝期限切れスヌーズは復帰済み）
            default -> state != InboxState.ARCHIVED && state != InboxState.SNOOZED;
        };
    }

    /**
     * 種類フィルタ（CMP-261002-1602）。畳んだカードは、構成メンバーの中に指定の種類の行が 1 つでもあれば出す
     * （代表の行の種類だけで判定すると、代表を actionUrl で選んだ結果、確認必須などの種類で絞ったときに
     * カードが消える）。
     */
    private static boolean matchesSourceTypes(Card card, List<InboxSourceType> sourceTypes) {
        return sourceTypes == null || sourceTypes.isEmpty()
                || card.members().stream().anyMatch(ref -> sourceTypes.contains(ref.sourceType()));
    }

    // ─────────────────────────────────────────────────────────────────
    // 2 段目: 表示するカードの中身
    // ─────────────────────────────────────────────────────────────────

    /**
     * 1 ページ分のカードに題名・本文・行き先・ラベル・提案を付ける。1 段目の後に消えた項目（削除・公開終了等）のカードは
     * 出さない（例外にしない）。
     */
    private List<InboxItemDto> loadItems(
            Long userId, List<Card> cards, Map<InboxItemRef, InboxItemStateEntity> states) {
        if (cards.isEmpty()) {
            return List.of();
        }
        Map<InboxItemRef, InboxItemContent> contents = fetchContents(userId, cards);
        Map<InboxItemRef, List<LabelDto>> labels = fetchLabels(userId,
                cards.stream().flatMap(card -> card.members().stream()).toList());

        List<InboxItemDto> items = new ArrayList<>(cards.size());
        for (Card card : cards) {
            InboxItemRow row = card.representative();
            InboxItemContent content = contents.get(row.ref());
            if (content == null) {
                continue;
            }
            InboxItemStateEntity overlay = states.get(row.ref());
            items.add(new InboxItemDto(
                    row.id(), row.sourceType(), row.sourceId(), content.title(), content.excerpt(), row.priority(),
                    row.scopeType() == null && row.scopeId() == null
                            ? null : new InboxItemDto.ScopeDto(row.scopeType(), row.scopeId(), null),
                    content.actionUrl(),
                    row.occurredAt() != null ? LocalDateTime.ofInstant(row.occurredAt(), ZoneOffset.UTC) : null,
                    card.state(), overlay != null ? overlay.getSnoozedUntil() : null,
                    unionLabels(card, labels), row.canonicalRef(), card.members().size(), card.members()));
        }
        return applySuggestions(userId, items);
    }

    /** 代表の題名・本文・行き先を、ソースごとに 1 回で読む。 */
    private Map<InboxItemRef, InboxItemContent> fetchContents(Long userId, List<Card> cards) {
        Map<InboxSourceType, List<Long>> idsByType = cards.stream().map(Card::representative)
                .collect(Collectors.groupingBy(InboxItemRow::sourceType, () -> new EnumMap<>(InboxSourceType.class),
                        Collectors.mapping(InboxItemRow::sourceId, Collectors.toList())));
        Map<InboxItemRef, InboxItemContent> contents = new HashMap<>();
        for (InboxSourceAdapter adapter : sourceAdapters) {
            List<Long> ids = idsByType.get(adapter.sourceType());
            if (ids != null) {
                adapter.fetchContents(userId, ids).forEach((id, content) ->
                        contents.put(new InboxItemRef(adapter.sourceType(), id), content));
            }
        }
        return contents;
    }

    /** カードに出すラベル（全メンバーの和集合・重複排除）。 */
    private static List<LabelDto> unionLabels(Card card, Map<InboxItemRef, List<LabelDto>> labels) {
        Map<UUID, LabelDto> union = new LinkedHashMap<>();
        for (InboxItemRef member : card.members()) {
            labels.getOrDefault(member, List.of()).forEach(label -> union.putIfAbsent(label.id(), label));
        }
        return new ArrayList<>(union.values());
    }

    /**
     * 指定した項目のラベルをまとめ取りする。リンクは種別ごと・1000 件ごとに 1 回、ラベル本体は全体で 1 回だけ引く。
     * 論理削除済みのラベルは {@code @SQLRestriction} で返らないので、孤児リンクは表示から外れる（設計書 §2.3）。
     */
    private Map<InboxItemRef, List<LabelDto>> fetchLabels(Long userId, List<InboxItemRef> refs) {
        List<InboxLabelLinkEntity> links = new ArrayList<>();
        forEachIdChunk(refs, (type, ids) -> links.addAll(
                labelLinkRepository.findByUserIdAndSourceTypeAndSourceIdIn(userId, type, ids)));
        if (links.isEmpty()) {
            return Map.of();
        }
        Map<UUID, LabelDto> labelById = labelRepository.findByIdIn(
                        links.stream().map(InboxLabelLinkEntity::getLabelId).collect(Collectors.toSet())).stream()
                .collect(Collectors.toMap(NotificationLabelEntity::getId, label -> new LabelDto(label.getId(),
                        label.getName(), label.getColor(), label.getIcon(), label.getSortOrder())));
        Map<InboxItemRef, List<LabelDto>> labels = new HashMap<>();
        for (InboxLabelLinkEntity link : links) {
            LabelDto label = labelById.get(link.getLabelId());
            if (label != null) {
                labels.computeIfAbsent(new InboxItemRef(link.getSourceType(), link.getSourceId()),
                        ref -> new ArrayList<>()).add(label);
            }
        }
        return labels;
    }

    /**
     * 各カードへ自動ラベリング提案（{@link SuggestedLabelDto}）を被せる（案C・非永続・読み取り時導出）。
     *
     * <p>提案は {@link InboxLabelSuggestionRules} の静的ルールで {@code (sourceType, priority)} から導出する。
     * <b>重複提案の抑制</b>: ユーザーが既に同義ラベル（既定名一致）を手作成済みなら、その {@code labelId} を
     * {@code existingLabelId} に詰める。さらにそのラベルが <b>当該カードに既に付与済み</b>なら提案自体を外す
     * （設計書 03 §10）。名寄せできない提案は {@code existingLabelId=null}（FE が find-or-create に倒す）。</p>
     *
     * <p>N+1 回避: ユーザーの現役ラベルは <b>1 回だけ</b>まとめ取りして名前→ID の写像を作る
     * （カード件数に依らず定数回）。提案が 1 件も出ないケースに備え、ラベルが無ければクエリも省く。</p>
     */
    private List<InboxItemDto> applySuggestions(Long userId, List<InboxItemDto> cards) {
        // 既定名 → labelId 写像（重複提案抑制・existingLabelId 解決用）。提案が出るカードがあるときだけ引く。
        Map<String, UUID> labelIdByDefaultName = null;

        List<InboxItemDto> result = new ArrayList<>(cards.size());
        for (InboxItemDto card : cards) {
            List<InboxLabelSuggestion> keys = suggestionRules.suggest(card.sourceType(), card.priority());
            if (keys.isEmpty()) {
                result.add(card);  // 提案なし＝そのまま（suggestedLabels は空リスト既定）
                continue;
            }
            if (labelIdByDefaultName == null) {
                labelIdByDefaultName = loadDefaultNameToLabelId(userId);
            }

            List<SuggestedLabelDto> suggestions = new ArrayList<>(keys.size());
            for (InboxLabelSuggestion key : keys) {
                UUID existingLabelId = labelIdByDefaultName.get(key.defaultName());
                // 既に同義ラベルが当該カードに付与済みなら重複提案を抑制する
                if (existingLabelId != null && cardHasLabel(card, existingLabelId)) {
                    continue;
                }
                suggestions.add(new SuggestedLabelDto(key, key.defaultColor(), existingLabelId));
            }
            result.add(card.withSuggestedLabels(suggestions));
        }
        return result;
    }

    /**
     * ユーザーの現役ラベル名（既定名と突合する小文字キー）→ labelId 写像を 1 クエリで作る。
     * 既定名と一致する手作成ラベルがあれば existingLabelId を埋め、重複提案抑制に使う。
     */
    private Map<String, UUID> loadDefaultNameToLabelId(Long userId) {
        Map<String, UUID> map = new HashMap<>();
        for (NotificationLabelEntity label : labelRepository.findByUserIdOrderBySortOrderAsc(userId)) {
            if (label.getName() != null) {
                // 後勝ちを避けるため最初の一致のみ採用（表示順が安定）
                map.putIfAbsent(label.getName(), label.getId());
            }
        }
        return map;
    }

    /** カードに指定 labelId のラベルが既に付与されているか。 */
    private boolean cardHasLabel(InboxItemDto card, UUID labelId) {
        return card.labels() != null
                && card.labels().stream().anyMatch(l -> labelId.equals(l.id()));
    }
}
