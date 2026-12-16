package com.mannschaft.app.pointcard.batch;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.auth.AuditEventType;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.errorreport.ErrorReportSeverity;
import com.mannschaft.app.errorreport.service.ErrorReportService;
import com.mannschaft.app.pointcard.entity.PointCardProviderEntity;
import com.mannschaft.app.pointcard.entity.UserPointCardEntity;
import com.mannschaft.app.pointcard.repository.UserPointCardRepository;
import com.mannschaft.app.pointcard.service.ProviderMatchService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * F18 Phase 5 P5-S4 — {@code provider_id IS NULL} カードの夜間再マッチバッチ。
 *
 * <p>カード初回登録時の fuzzy match で運営プロバイダーマスタにヒットしなかったカード
 * （= {@code provider_id IS NULL} の「自由入力カード」）を、毎晩 03:00 (Asia/Tokyo) に
 * 再評価する。プロバイダーマスタへの新規追加・シノニム辞書編集（Phase 4 P4-S3）の効果を
 * 既存カードに遡及反映するための補助バッチである。
 *
 * <h2>背景</h2>
 * <p>{@link ProviderMatchService} は起動時とマスタ更新時（{@code ProviderCacheRefreshEvent}）に
 * キャッシュを再構築するため新規登録カードへは即時反映されるが、既に保存済みの
 * {@code provider_id=NULL} レコードは UPDATE されない。バッチで再走することで
 * 「過去に〇〇ポイントと自由入力したカードが、運営マスタ追加後に自動でロゴ付きになる」体験を実現する。
 *
 * <h2>設計判断（マスター御裁可済み）</h2>
 * <ul>
 *   <li><strong>cron 03:00 (Asia/Tokyo)</strong>: F15.4 の 02:00 集計バッチと被らない時刻を選定</li>
 *   <li><strong>chunk-size 1000</strong>: メモリ圧迫回避 + 1 トランザクション粒度。
 *       1 チャンクごとに {@link Propagation#REQUIRES_NEW} で別トランザクションに切る</li>
 *   <li><strong>個別失敗スキップ続行</strong>: 1 件の例外でバッチ全体を倒さない</li>
 *   <li><strong>集計監査ログ 1 件のみ</strong>: 1 万件 UPDATE しても監査ログ爆発を起こさない</li>
 *   <li><strong>失敗率 10% 超で Sentry HIGH 通知</strong>: 暗号化復号失敗や DB 障害の検知</li>
 * </ul>
 *
 * <h2>原則準拠</h2>
 * <ul>
 *   <li>CLAUDE.md 原則 5: pointcard ドメイン内のみで完結（@Transactional 越境なし）</li>
 *   <li>{@link SchedulerLock} で複数インスタンス同時起動を防止
 *       （ShedLock v6.2.0 + V11.010 shedlock テーブル）</li>
 *   <li>{@link ConditionalOnProperty} で local 環境などに Bean 登録回避経路を残す</li>
 * </ul>
 *
 * <h2>設計書</h2>
 * <p>{@code docs/features/F18_point_card_wallet.md} §15 Phase 5 / §16 残課題 / §11 監査ログ</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(
        prefix = "pointcard.rematch-batch",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class PointCardRematchBatchService {

    /** ShedLock のジョブ名（テスト・運用ログから参照されるため定数化）。 */
    static final String JOB_NAME = "pointCardRematchBatch";

    /** 高失敗率 Sentry 通知の閾値（10%）。 */
    static final double HIGH_FAILURE_RATIO = 0.10;

    /** キーセットページングの起点（全 UUID の最小値。UUIDv7 の ID はすべてこれより大きい）。 */
    static final UUID MIN_UUID = new UUID(0L, 0L);

    private final UserPointCardRepository userPointCardRepository;
    private final ProviderMatchService providerMatchService;
    private final AuditLogService auditLogService;
    private final ErrorReportService errorReportService;

    /**
     * 自分自身の Spring プロキシを取り出すための遅延解決プロバイダ（CMP-260912-1524）。
     *
     * <p>{@link #execute()} から {@link #processChunk(UUID, int)} を素の {@code this} 呼び出しに
     * すると AOP プロキシを経由せず、{@code @Transactional(propagation = REQUIRES_NEW)} が
     * <b>まったく効かない</b>。呼び出し元もトランザクションを張っていないため、
     * チャンクは「1 トランザクション」ではなく Spring Data 既定の
     * {@code @Transactional} による<b>カード 1 件ごとの独立コミット</b>になっていた。
     * その状態でチャンク後段が落ちると、途中まで書き換えた {@code provider_id} だけが
     * 巻き戻らずに残る（症状として表面化しないまま部分適用が蓄積する）。</p>
     *
     * <p>別 Bean への切り出しではなく自己プロキシを採るのは、監査ログ・Sentry 通知を含む
     * バッチの責務を 1 クラスに保ったまま最小差分で直せるため（前例: CMP-260910-1556）。
     * {@code ObjectProvider} は遅延解決なので自己参照による循環依存にならない。</p>
     */
    private final ObjectProvider<PointCardRematchBatchService> selfProvider;

    @Value("${pointcard.rematch-batch.chunk-size:1000}")
    private int chunkSize;

    /**
     * 毎晩 03:00 (Asia/Tokyo) に起動するエントリポイント。
     *
     * <p>{@link Transactional} は付けず、チャンク単位で {@link #processChunk(UUID, int)} に
     * {@link Propagation#REQUIRES_NEW} で別トランザクションを切る。これにより
     * 一括 rollback / 長時間ロック / メモリ圧迫を回避する。
     *
     * <p>処理終了後、件数集計を {@link AuditEventType#POINT_CARD_REMATCH_BATCH_EXECUTED}
     * 監査ログに 1 件のみ記録する。失敗率が 10% を超えた場合は
     * {@link ErrorReportService#recordBackendException} で Sentry HIGH 通知を投げる。
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.SKIP_WHEN_DISABLED,
            gateKeys = {"FEATURE_EXTENDED_SCOPE_ENABLED"},
            reason = "閉鎖中はプロバイダー未確定（provider_id NULL）のポイントカードの再マッチングが止まる。運営プロバイダーマスタ・シノニム辞書との照合を毎回現在の設定で行い直し、結果は集計の監査ログ 1 件だけで通知を出さない。再開後の次回実行で追いつく（cron は ConditionalOnProperty でも無効化できる）")
    @Scheduled(cron = "${pointcard.rematch-batch.cron:0 0 3 * * *}", zone = "Asia/Tokyo")
    @SchedulerLock(
            name = JOB_NAME,
            lockAtMostFor = "PT15M",
            lockAtLeastFor = "PT1M")
    @BatchEndpoint(name = "pointcard-rematch",
            description = "プロバイダー未確定(provider_id NULL)のポイントカードをマスタ・シノニム辞書に照らして毎晩03:00に再マッチングする")
    public void execute() {
        long startedAt = System.currentTimeMillis();
        log.info("[PointCardRematchBatch] 再マッチバッチ開始: chunkSize={}", chunkSize);

        int total = 0;
        int matched = 0;
        int skipped = 0;

        // キーセット（カーソル）方式: チャンクをコミットするとマッチ済みカードが対象集合から抜けるため、
        // オフセットではなく「最後に処理した ID より大きいもの」を取り続ける（CMP-260916-0055）
        UUID cursor = MIN_UUID;
        int chunkIndex = 0;
        while (true) {
            ChunkResult result;
            try {
                result = self().processChunk(cursor, chunkSize);
            } catch (RuntimeException e) {
                // チャンク全体が失敗した場合（DB ロック競合など）はバッチ全体を継続せず終了し、
                // Sentry 通知を投げる（DB 接続断のような致命傷を握りつぶさないため）
                log.error("[PointCardRematchBatch] チャンク処理が失敗しました: chunkIndex={}, afterId={}", chunkIndex, cursor, e);
                errorReportService.recordBackendException(e, null, ErrorReportSeverity.HIGH);
                break;
            }

            total += result.processed;
            matched += result.matched;
            skipped += result.skipped;

            if (result.lastPage) {
                break;
            }
            cursor = result.lastId;
            chunkIndex++;
        }

        long durationMs = System.currentTimeMillis() - startedAt;

        // 失敗率（処理対象に対するスキップ件数の割合）を算出
        double failureRatio = total == 0 ? 0.0 : (double) skipped / (double) total;
        boolean highFailure = total > 0 && failureRatio > HIGH_FAILURE_RATIO;

        // 集計監査ログを 1 件発火（バッチ実行のため userId / teamId / orgId はすべて null）
        String metadata = String.format(
                "{\"total\":%d,\"matched\":%d,\"skipped\":%d,\"durationMs\":%d}",
                total, matched, skipped, durationMs);
        auditLogService.record(
                AuditEventType.POINT_CARD_REMATCH_BATCH_EXECUTED.name(),
                null, null, null, null,
                null, null, null,
                metadata);

        log.info("[PointCardRematchBatch] 再マッチバッチ完了: total={}, matched={}, skipped={}, durationMs={}",
                total, matched, skipped, durationMs);

        // 失敗率が閾値を超えていれば Sentry HIGH 通知（暗号化復号失敗の蓄積や DB 障害の早期検知）
        if (highFailure) {
            String message = String.format(
                    "PointCardRematchBatch 失敗率閾値超過: skipped=%d/total=%d (%.1f%%) > %.1f%%",
                    skipped, total, failureRatio * 100, HIGH_FAILURE_RATIO * 100);
            log.warn("[PointCardRematchBatch] {}", message);
            errorReportService.recordBackendException(
                    new PointCardRematchHighFailureException(message),
                    null,
                    ErrorReportSeverity.HIGH);
        }
    }

    /**
     * 自分自身の Spring プロキシを返す。
     *
     * <p>トランザクション境界を跨ぐ内部呼び出しは必ず本メソッド経由で行うこと。</p>
     */
    private PointCardRematchBatchService self() {
        return selfProvider.getObject();
    }

    /**
     * 1 チャンクを別トランザクションで処理する。
     *
     * <p><b>必ず {@link #self()} 経由で呼ぶこと。</b>同一 Bean 内の自己呼び出しでは
     * プロキシを通らず {@code REQUIRES_NEW} が無効化され、チャンクの一部だけが
     * コミットされた状態が残る（CMP-260912-1524）。</p>
     *
     * <p>{@link Propagation#REQUIRES_NEW} を採用する理由:
     * <ul>
     *   <li>個別カードの暗号化復号失敗（{@code IllegalArgumentException}）が連鎖して
     *       バッチ全体をロールバックさせないため</li>
     *   <li>長時間トランザクションによるロック保持を避けるため</li>
     *   <li>失敗チャンクの影響を最小化（その 1 チャンクだけ脱落、次チャンクは継続）</li>
     * </ul>
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ChunkResult processChunk(UUID afterId, int size) {
        List<UserPointCardEntity> targets = userPointCardRepository
                .findRematchTargetsAfter(afterId, PageRequest.of(0, size));
        UUID lastId = targets.isEmpty() ? afterId : targets.get(targets.size() - 1).getId();
        int processed = targets.size();
        int matched = 0;
        int skipped = 0;

        for (UserPointCardEntity card : targets) {
            UUID cardId = card.getId();
            try {
                String displayName = card.getDisplayName();
                Optional<PointCardProviderEntity> opt = providerMatchService.matchProvider(displayName);
                if (opt.isPresent()) {
                    card.setProviderId(opt.get().getId());
                    userPointCardRepository.save(card);
                    matched++;
                }
                // マッチしなかった場合は UPDATE 不要（依然 NULL のまま、次回の再マッチに賭ける）
            } catch (RuntimeException e) {
                // 個別カードの失敗（暗号化復号失敗 / 楽観ロック競合 / 永続化エラー）は
                // スキップ扱いとし、バッチを止めない
                skipped++;
                log.warn("[PointCardRematchBatch] 再マッチ失敗（スキップ）: cardId={}", cardId, e);
            }
        }

        return new ChunkResult(processed, matched, skipped, targets.size() < size, lastId);
    }

    /**
     * 1 チャンクの処理結果を保持する不変値オブジェクト。
     *
     * <p>{@code lastPage} は取得件数がチャンクサイズ未満のとき {@code true}（全件処理完了）。
     * {@code lastId} は次チャンクのカーソル（このチャンクで最後に取得したカードの ID）。
     */
    record ChunkResult(int processed, int matched, int skipped, boolean lastPage, UUID lastId) {
    }

    /**
     * Sentry 通知用の専用例外。スタックトレース付きで {@code error_reports} に
     * 蓄積し、運用者が再マッチバッチの異常を即座にキャッチできるようにする。
     */
    static final class PointCardRematchHighFailureException extends RuntimeException {
        PointCardRematchHighFailureException(String message) {
            super(message);
        }
    }
}
