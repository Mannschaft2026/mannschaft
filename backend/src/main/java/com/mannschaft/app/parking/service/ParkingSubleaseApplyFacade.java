package com.mannschaft.app.parking.service;

import com.mannschaft.app.parking.ParkingScopeType;
import com.mannschaft.app.parking.dto.ApplySubleaseRequest;
import com.mannschaft.app.parking.dto.SubleaseApplicationResponse;
import com.mannschaft.app.proxy.ProxyInputContext;
import com.mannschaft.app.proxy.service.ProxyInputExecutionRecorder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * サブリース申込の入口（CMP-261124-2329）。申込（parking）と代理入力の記録（proxy・auth）を順に確定させる。
 *
 * <p><b>{@code @Transactional} を付けない</b>。申込・代理記録・監査ログは別ドメインの表で、1 つの
 * {@code @Transactional} でまたぐと CLAUDE.md DB 設計の原則 #5（D-3 越境 Repository 依存 / D-3T 推移的到達）に反する。
 * そこで各ドメインの短いトランザクションを順に呼ぶ同期 Saga にする。</p>
 * <ol>
 *   <li>{@link ParkingSubleaseService#apply}（parking の TX）で申込を確定する。</li>
 *   <li>代理入力なら {@link ProxyInputExecutionRecorder#recordExecution}（proxy の TX ＋監査ログ）で記録する。</li>
 *   <li>2 の代理記録が失敗したら {@link ParkingSubleaseService#discardApplication}（parking の TX）で 1 の申込を
 *       取り消してから例外を返す（補償）。「代理記録の無い代理申込」を残さない。</li>
 * </ol>
 *
 * <p>呼び出し元に既存のトランザクションがある場合（結合テスト等）は各 TX がそれに参加し、物理 1 TX になる。
 * 1 と 2 の間は申込だけが見える短い時間窓があるが、申込は PENDING で承認・通知の副作用を持たないため許容する。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ParkingSubleaseApplyFacade {

    /** 代理記録の対象種別（{@code proxy_input_records.target_entity_type}）。 */
    static final String PROXY_TARGET_TYPE = "PARKING_SUBLEASE_APPLICATION";

    /** 同意書の機能スコープ（譲渡希望申込と同じ {@code PARKING_APPLICATION}）。 */
    static final String PROXY_FEATURE_SCOPE = "PARKING_APPLICATION";

    private final ParkingSubleaseService subleaseService;
    private final ProxyInputContext proxyInputContext;
    private final ProxyInputExecutionRecorder proxyInputExecutionRecorder;

    /**
     * サブリースに申し込む。申込者の解決・車両の所有照合は入口（Controller）で済ませてから呼ぶ。
     *
     * @param scopeType   スコープ種別（TEAM / ORGANIZATION）
     * @param scopeId     スコープ ID
     * @param spaceIds    スコープの区画 ID 一覧
     * @param subleaseId  サブリース ID
     * @param applicantId 申込者（通常は操作者、代理入力時は代理対象者）
     * @param request     申込内容
     */
    public SubleaseApplicationResponse apply(String scopeType, Long scopeId, List<Long> spaceIds, Long subleaseId,
                                             Long applicantId, ApplySubleaseRequest request) {
        SubleaseApplicationResponse response = subleaseService.apply(spaceIds, subleaseId, applicantId, request);
        if (!proxyInputContext.isProxy()) {
            return response;
        }
        Long teamId = ParkingScopeType.TEAM.name().equals(scopeType) ? scopeId : null;
        try {
            proxyInputExecutionRecorder.recordExecution(PROXY_FEATURE_SCOPE, PROXY_TARGET_TYPE, response.getId(), teamId);
        } catch (RuntimeException recordFailure) {
            log.error("代理入力の記録に失敗したためサブリース申込を補償します: applicationId={}", response.getId(), recordFailure);
            try {
                subleaseService.discardApplication(response.getId());
            } catch (RuntimeException compensationFailure) {
                // 補償の失敗は元の失敗に添えて返す（握りつぶさない）。残った申込はログの applicationId で追える。
                recordFailure.addSuppressed(compensationFailure);
            }
            throw recordFailure;
        }
        return response;
    }
}
