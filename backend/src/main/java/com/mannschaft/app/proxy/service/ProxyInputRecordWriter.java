package com.mannschaft.app.proxy.service;

import com.mannschaft.app.proxy.entity.ProxyInputRecordEntity;
import com.mannschaft.app.proxy.repository.ProxyInputRecordRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 代理入力記録（{@code proxy_input_records}）の書き込み（F14.1・CMP-261124-2329）。
 *
 * <p>proxy ドメインの Repository だけに触れる短いトランザクション。他ドメインからは
 * {@link ProxyInputExecutionRecorder} 経由で呼ばれ、他ドメインの {@code @Transactional} の内側には入らない
 * （D-3 / D-3T）。同意書・対象エンティティの組で冪等（紙運用の二重登録防止。{@code uq_idempotent}）。</p>
 */
@Service
@RequiredArgsConstructor
public class ProxyInputRecordWriter {

    private final ProxyInputRecordRepository proxyInputRecordRepository;

    /**
     * 代理入力記録を保存する。同じ同意書・対象エンティティの記録が既にあれば新たに作らない。
     *
     * @return 記録 ID と、今回新たに作ったかどうか
     */
    @Transactional
    public ProxyInputRecordResult record(ProxyInputRecordCommand command) {
        return proxyInputRecordRepository.findByProxyInputConsentIdAndTargetEntityTypeAndTargetEntityId(
                        command.consentId(), command.targetEntityType(), command.targetEntityId())
                .map(existing -> new ProxyInputRecordResult(existing.getId(), false))
                .orElseGet(() -> new ProxyInputRecordResult(proxyInputRecordRepository.save(
                        ProxyInputRecordEntity.create(
                                command.consentId(),
                                command.subjectUserId(),
                                command.proxyUserId(),
                                command.featureScope(),
                                command.targetEntityType(),
                                command.targetEntityId(),
                                ProxyInputRecordEntity.InputSource.valueOf(command.inputSource()),
                                command.originalStorageLocation())).getId(), true));
    }

    /** 代理入力記録の保存内容。 */
    public record ProxyInputRecordCommand(
            Long consentId,
            Long subjectUserId,
            Long proxyUserId,
            String featureScope,
            String targetEntityType,
            Long targetEntityId,
            String inputSource,
            String originalStorageLocation) {
    }

    /** 保存結果（記録 ID・今回新たに作ったか）。 */
    public record ProxyInputRecordResult(Long recordId, boolean created) {
    }
}
