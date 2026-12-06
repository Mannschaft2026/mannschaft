package com.mannschaft.app.advertising.campaign.service;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.advertising.campaign.entity.AdMessagingCampaign;
import com.mannschaft.app.advertising.campaign.enums.AdCampaignStatus;
import com.mannschaft.app.advertising.campaign.repository.AdMessagingCampaignRepository;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * F09.17 Phase 11-b/c キャンペーン配信ワーカー。
 *
 * <p>1 分間隔で {@code status='DELIVERING' AND starts_at &lt;= now AND ends_at &gt;= now} の
 * キャンペーンをスキャンし、{@link AdAudienceResolver#streamCandidateUserIds} で取得した
 * 各ユーザーに対して {@link AdCampaignDeliveryDispatcher#deliverForUser} を呼ぶ。</p>
 *
 * <h3>実行制御と重複配信防止の担当分離（二重の守り）</h3>
 * <p>{@code @SchedulerLock} は複数ノードでの本メソッド自体の並列起動を防ぐ。
 * {@link #loadActiveCampaigns()} の {@code SELECT ... FOR UPDATE} はロック保持区間が
 * その小さな {@link TransactionTemplate} 管理の TX 内（候補キャンペーン一覧の取得のみ）に限られ、
 * 後続の {@link #processCampaign} には及ばない。</p>
 *
 * <p>「同一ユーザーへの重複配信を実際に防ぐ」役割は Valkey と DB の二重で担う。
 * {@link AdCampaignDeliveryDispatcher#deliverForUser} は
 * {@link AdFrequencyCapService#tryConsume}（Valkey INCR による原子的な週次消費枠判定）に加え、
 * {@link AdCampaignDeliveryClaimService#tryClaim}（{@code (campaign_id, user_id, week_start)} の
 * DB 一意制約による claim-then-act）の両方を通過した場合のみ実配信する。Valkey が落ちても
 * DB 側の一意制約が構造的に二重配信を防ぎ、Valkey は上限（週内の配信可能回数）管理に専念できる
 * （並行 claim に対する原子性の実証は {@code AdCampaignDeliveryClaimServiceIntegrationTest} を参照）。</p>
 *
 * <p>{@link AdAudienceResolver#streamCandidateUserIds} が返す候補は現状すでに全件メモリ上へ
 * 展開されるため（{@link AdAudienceResolver} 側の実装事情。SQL ページングではない）、
 * 「今週 claim 済み」のユーザーの除外も {@link AdCampaignDeliveryClaimService#findClaimedUserIds}
 * で取得したメモリ上の集合との突き合わせで行う。重要なのは<b>除外を {@link #CHUNK_SIZE} 件への
 * チャンク化より必ず前に行う</b>ことで、これにより配信済みユーザーが取得上限を占有し続け
 * 未配信ユーザーへ永久に届かなくなる「飢餓」を防げる（除外をチャンク化の後や dispatcher 側に
 * 回すと、chunk の中身が既配信ユーザーで埋まり得るため飢餓が起こり得る）。</p>
 *
 * <p>{@link #deliveryCursorByCampaignId} はノード内メモリのみで保持するベストエフォートの
 * キーセットカーソルであり、1 回の実行時間を有界化する目的に限定される（再起動で先頭に
 * 巻き戻り、以後の周回で処理済みユーザーへも再試行され得る）。claim 済みユーザーは既に候補から
 * 除外されているため、この巻き戻りで再試行されるのは「未配信のまま」のユーザーのみであり、
 * 二重配信には繋がらない。</p>
 *
 * <h3>独立失敗</h3>
 * <p>キャンペーン単位はトランザクション無し（{@link AdCampaignDeliveryDispatcher} が
 * user 単位で {@code REQUIRES_NEW}）。1 キャンペーンの失敗は次のキャンペーンに進める。</p>
 *
 * <h3>cron 設定</h3>
 * <ul>
 *   <li>本番: {@code mannschaft.ad.delivery.cron=0 * * * * *}（毎分 0 秒）</li>
 *   <li>テスト: プロパティで上書き可</li>
 * </ul>
 */
@Component
@Slf4j
public class AdCampaignDeliveryWorker {

    /** 候補ユーザーチャンクサイズ（設計書 §8 行 1013）。1 回の実行で処理する上限件数。 */
    static final int CHUNK_SIZE = 1000;

    private final AdMessagingCampaignRepository campaignRepository;
    private final AdAudienceResolver audienceResolver;
    private final AdCampaignDeliveryDispatcher dispatcher;
    private final AdCampaignDeliveryClaimService claimService;

    /**
     * 候補キャンペーン取得を実トランザクションで包むためのテンプレート。
     *
     * <p>同一 bean 内の {@code this.xxx()} 呼出しは Spring のプロキシを通らず {@code @Transactional} が
     * 効かない（{@code FOR UPDATE} が {@code TransactionRequiredException} になる。CMP-261009-0010）。
     * そのため宣言的 TX ではなくプログラム的 TX で境界を明示する。</p>
     */
    private static final int LOAD_TX_TIMEOUT_SECONDS = 10;

    private final TransactionTemplate transactionTemplate;

    public AdCampaignDeliveryWorker(AdMessagingCampaignRepository campaignRepository,
                                    AdAudienceResolver audienceResolver,
                                    AdCampaignDeliveryDispatcher dispatcher,
                                    AdCampaignDeliveryClaimService claimService,
                                    PlatformTransactionManager transactionManager) {
        this.campaignRepository = campaignRepository;
        this.audienceResolver = audienceResolver;
        this.dispatcher = dispatcher;
        this.claimService = claimService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        // 候補一覧の SELECT ... FOR UPDATE だけを包む短い TX。行ロック待ちや DB 停止で毎分の配信が
        // 無期限に詰まらないよう上限を置く（@SchedulerLock の lockAtMostFor=5m より十分短い値）。
        this.transactionTemplate.setTimeout(LOAD_TX_TIMEOUT_SECONDS);
    }

    /**
     * キャンペーンごとの「直近まで処理した user_id」カーソル（キーセットページング用）。
     *
     * <p>1 回の実行で候補ユーザー全員を処理しようとすると {@code lockAtMostFor} を超過しうるため、
     * {@link #CHUNK_SIZE} 件ずつ user_id 昇順で処理し、続きは次回起動時にこのカーソルから再開する。
     * 全件処理し終えたら先頭へ巻き戻り、周回し続ける。</p>
     *
     * <p>このカーソルはノード内メモリのみで保持する（bean 単位のベストエフォート）。再起動時は
     * 先頭から再開するため、頻繁な再起動が続く環境では後方の候補が相対的に遅れて処理される
     * リスクが残る。</p>
     */
    private final Map<UUID, Long> deliveryCursorByCampaignId = new ConcurrentHashMap<>();

    /**
     * @Scheduled で 1 分間隔起動。{@code @SchedulerLock} で多重実行防止。
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.SKIP_WHEN_DISABLED,
            gateKeys = {"FEATURE_PROMOTION_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"},
            reason = "止まるのは広告配信そのものであり、広告機能を閉じる目的と一致する。配信カーソルはメモリ上の再開位置に過ぎず既存行の整合性は壊れない")
    @Scheduled(cron = "${mannschaft.ad.delivery.cron:0 * * * * *}", zone = "Asia/Tokyo")
    @SchedulerLock(name = "adCampaignDelivery", lockAtMostFor = "5m", lockAtLeastFor = "30s")
    @BatchEndpoint(name = "ad-campaign-delivery",
            description = "配信中(DELIVERING)のメッセージ型広告キャンペーンを毎分スキャンし、対象ユーザーへ配信する（処理件数=少なくとも1チャネルが正常完了したキャンペーン×受信者の組数。1組は1件で、BANNERは予約確定を正常完了とみなす）")
    public Integer runDelivery() {
        long startMs = System.currentTimeMillis();
        log.info("AdCampaignDeliveryWorker 開始");

        List<AdMessagingCampaign> targets = loadActiveCampaigns();
        log.info("AdCampaignDeliveryWorker 対象キャンペーン数={}", targets.size());

        int totalDelivered = 0;
        int totalUsers = 0;
        for (AdMessagingCampaign campaign : targets) {
            try {
                DeliveryResult r = processCampaign(campaign);
                totalDelivered += r.delivered();
                totalUsers += r.users();
            } catch (RuntimeException ex) {
                // 個別キャンペーン失敗は全体停止させず次に進める
                log.error("AdCampaignDeliveryWorker キャンペーン処理失敗 campaignId={}",
                        campaign.getId(), ex);
            }
        }

        log.info("AdCampaignDeliveryWorker 完了 所要={}ms 対象={} ユーザー数合計={} 配信成功={}",
                System.currentTimeMillis() - startMs, targets.size(), totalUsers, totalDelivered);
        return totalDelivered;
    }

    /**
     * 対象キャンペーンを {@code SELECT ... FOR UPDATE} で取得する。
     *
     * <p>{@link TransactionTemplate}（REQUIRED。呼出し元は TX 無しのため新規 TX）の境界はこのメソッド内で完結し、
     * ロックはトランザクションコミット時に即解放される
     * （ループ全体のロック保持を避け、1 回の実行時間を有界化する）。したがってこのロックは<b>重複配信防止を担わない</b>。
     * 実体は、他トランザクションが進行中の更新をコミットするまで待ち、最新のコミット済みデータで候補一覧を
     * 読むことだけである。重複配信の防止は {@code @SchedulerLock}（多重起動防止）と Claim（DB 一意制約）が担う
     * （クラス Javadoc「実行制御と重複配信防止の担当分離」を参照）。</p>
     */
    List<AdMessagingCampaign> loadActiveCampaigns() {
        return transactionTemplate.execute(status -> campaignRepository.findActiveDeliveringForUpdate(
                AdCampaignStatus.DELIVERING, LocalDateTime.now()));
    }

    /**
     * 1 キャンペーンを処理する。トランザクションは持たず、{@link AdCampaignDeliveryDispatcher}
     * の REQUIRES_NEW に user 単位の境界を委ねる。
     *
     * <p>候補ユーザーを user_id 昇順に並べ、前回カーソルより後ろから {@link #CHUNK_SIZE} 件のみ処理する
     * （有界化）。末尾まで到達したら次回はカーソルを先頭へ巻き戻す。</p>
     */
    DeliveryResult processCampaign(AdMessagingCampaign campaign) {
        UUID campaignId = campaign.getId();
        long cursor = deliveryCursorByCampaignId.getOrDefault(campaignId, Long.MIN_VALUE);

        List<Long> candidates;
        try (Stream<Long> stream = audienceResolver.streamCandidateUserIds(campaignId)) {
            candidates = stream.sorted().toList();
        }

        // 既に今週 claim 済みのユーザーを候補から除外する。この除外は必ず CHUNK_SIZE への
        // 切り出しより前に行う（順序が本質。取得上限を配信済みユーザーが占有し続け、未配信
        // ユーザーへ永久に届かなくなる「飢餓」を防ぐため）。audienceResolver の候補は現状すでに
        // 全件メモリ上にあるためアプリ側フィルタだが、順序さえ守れば SQL 側絞り込みと同じ効果になる。
        // 週境界はユーザー TZ 依存で単一の値に定まらないため、
        // AdCampaignDeliveryClaimService#findClaimedUserIds が安全マージンを取った範囲で検索する。
        Set<Long> alreadyClaimed = claimService.findClaimedUserIds(campaignId, LocalDate.now());
        List<Long> unclaimedCandidates = candidates.stream()
                .filter(id -> !alreadyClaimed.contains(id))
                .toList();

        List<Long> targetUsers = unclaimedCandidates.stream()
                .filter(id -> id > cursor)
                .limit(CHUNK_SIZE)
                .toList();
        boolean reachedEnd = targetUsers.size() < CHUNK_SIZE;
        if (targetUsers.isEmpty() && !unclaimedCandidates.isEmpty()) {
            // カーソルが末尾を超えている（全件処理済み）→ 先頭から巻き戻して 1 チャンク処理する
            targetUsers = unclaimedCandidates.stream().limit(CHUNK_SIZE).toList();
            reachedEnd = targetUsers.size() < CHUNK_SIZE;
        }

        int delivered = 0;
        int skippedAlreadyClaimed = 0;
        int skippedFreqCapUnavailable = 0;
        int users = 0;
        for (Long userId : targetUsers) {
            users++;
            try {
                AdDeliveryOutcome outcome = dispatcher.deliverForUser(campaign, userId);
                switch (outcome) {
                    case DELIVERED -> delivered++;
                    case SKIPPED_ALREADY_CLAIMED -> skippedAlreadyClaimed++;
                    case SKIPPED_FREQ_CAP_UNAVAILABLE -> skippedFreqCapUnavailable++;
                    case SKIPPED -> { /* 通常スキップ（ブロック・FreqCap 超過・全 opt-out 等） */ }
                }
            } catch (RuntimeException ex) {
                log.warn("AdCampaignDeliveryWorker user 配信失敗 campaignId={} userId={}",
                        campaignId, userId, ex);
            }
        }

        if (!targetUsers.isEmpty()) {
            long lastProcessed = targetUsers.get(targetUsers.size() - 1);
            if (reachedEnd) {
                deliveryCursorByCampaignId.remove(campaignId);
            } else {
                deliveryCursorByCampaignId.put(campaignId, lastProcessed);
            }
        }

        log.info("AdCampaignDeliveryWorker キャンペーン完了 campaignId={} 候補数={} 除外済(claim)={} "
                        + "users={} delivered={} skip-already-claimed={} skip-freqcap-unavailable={}",
                campaignId, candidates.size(), alreadyClaimed.size(), users, delivered,
                skippedAlreadyClaimed, skippedFreqCapUnavailable);
        return new DeliveryResult(users, delivered);
    }

    /** 1 キャンペーン処理の集計値。 */
    record DeliveryResult(int users, int delivered) {
    }
}
