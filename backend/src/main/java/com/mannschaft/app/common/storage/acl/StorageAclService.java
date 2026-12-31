package com.mannschaft.app.common.storage.acl;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.StorageErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/** Presigned upload の ACL 登録と、添付先への原子的 claim を担う共通サービス。 */
@Service
@RequiredArgsConstructor
public class StorageAclService {

    private final StorageAclRepository repository;
    @org.springframework.beans.factory.annotation.Qualifier("utcClock")
    private final Clock clock;

    /**
     * 渡された key と大文字小文字まで一致する台帳の行を返す。台帳の照合順序は大文字小文字を区別しないことがあるため、
     * Java 側で厳密に一致させる。所有者・用途などの認可は行わないので、呼び出し側が照合すること。
     */
    public Optional<IssuedKey> findByExactFileKey(String fileKey) {
        return repository.findByFileKey(fileKey)
                .filter(acl -> acl.getFileKey().equals(fileKey))
                .map(acl -> new IssuedKey(acl.getFileKey(), acl.getOwnerId(), acl.getContentType()));
    }

    /**
     * 要求されたキーが、この所有者・スコープ・親参照（用途）向けに発行されたものかを照合し、台帳の行を返す。
     *
     * <p>一致しなければ、未発行のキーと同じ {@link StorageErrorCode#ACL_NOT_FOUND} で断る。台帳の値を使って
     * 何かを保存する前に呼ぶこと（他人のキーの有無が、保存の失敗の違いから分からないようにする）。
     * 期限と使用済みの判定はここではせず、{@link #claimPending} が行う。</p>
     */
    public IssuedKey requireIssued(String fileKey, Long ownerId, StorageAclScope scope,
                                   StorageAclContentReference parentContentReference) {
        return repository.findByFileKey(fileKey)
                .filter(acl -> acl.getFileKey().equals(fileKey))
                .filter(acl -> isOwnedBy(acl, ownerId, scope, parentContentReference))
                .map(acl -> new IssuedKey(acl.getFileKey(), acl.getOwnerId(), acl.getContentType()))
                .orElseThrow(() -> new BusinessException(StorageErrorCode.ACL_NOT_FOUND));
    }

    /** {@link #findByExactFileKey}・{@link #requireIssued} の結果（台帳に記録した key・所有者・contentType）。 */
    public record IssuedKey(String fileKey, Long ownerId, String contentType) {
    }

    /** CONTENT_BOUND の PENDING ACL を登録する。親コンテンツ参照は添付束縛先に使わない。 */
    @Transactional
    public void registerPending(String fileKey, Long ownerId, StorageAclScope scope, String contentType,
                                Duration ttl, StorageAclContentReference parentContentReference) {
        validatePendingArguments(fileKey, ownerId, scope, contentType, ttl);
        if (parentContentReference == null) {
            throw new BusinessException(StorageErrorCode.ACL_INVALID_REQUEST);
        }
        if (repository.findByFileKey(fileKey).isPresent()) {
            throw new BusinessException(StorageErrorCode.ACL_CLAIM_CONFLICT);
        }
        repository.save(StorageAclEntity.builder()
                .fileKey(fileKey)
                .ownerId(ownerId)
                .scopeType(scope.type())
                .scopeKey(scope.scopeKey())
                .aclMode(StorageAclMode.CONTENT_BOUND)
                .contentType(contentType)
                .parentContentReferenceType(parentContentReference.type())
                .parentContentReferenceKey(parentContentReference.key())
                .status(StorageAclStatus.PENDING)
                .expiresAt(Instant.now(clock).plus(ttl))
                .build());
    }

    /** 既存 producer の互換入口。課金スコープではなく ACL 所有スコープとして変換する。 */
    @Transactional
    public void registerPending(String fileKey, Long ownerId, String scopeType, Long scopeId,
                                String contentType, Duration ttl, String referenceType, Long referenceId) {
        StorageAclScope scope = legacyScope(scopeType, scopeId, ownerId);
        validatePendingArguments(fileKey, ownerId, scope, contentType, ttl);
        if (repository.findByFileKey(fileKey).isPresent()) {
            throw new BusinessException(StorageErrorCode.ACL_CLAIM_CONFLICT);
        }
        repository.save(StorageAclEntity.builder()
                .fileKey(fileKey)
                .ownerId(ownerId)
                .scopeType(scope.type())
                .scopeKey(scope.scopeKey())
                .legacyScopeId(scopeId)
                .aclMode(StorageAclMode.CONTENT_BOUND)
                .contentType(contentType)
                .legacyReferenceType(referenceType)
                .legacyReferenceId(referenceId)
                .status(StorageAclStatus.PENDING)
                .expiresAt(Instant.now(clock).plus(ttl))
                .build());
    }

    /**
     * サーバーが生成した複製先の file key に、束縛済み（CLAIMED）の CONTENT_BOUND ACL を一括で登録する
     * （CMP-261207-0834 の掲載申請の画像の複製用）。
     *
     * <p>複製先の key は呼び出し側が乱数で生成した未使用の key で、利用者のアップロードを経ないので PENDING を挟まない。
     * 件数に比例した SELECT を出さないよう、既存行の事前照会はせず INSERT だけを行う（key の重複は一意キーで失敗する）。</p>
     *
     * @param registrations 登録する ACL
     */
    @Transactional
    public void registerClaimed(java.util.List<ClaimedRegistration> registrations) {
        if (registrations == null || registrations.isEmpty()) {
            return;
        }
        Instant expiresAt = Instant.now(clock).plus(Duration.ofHours(1));
        java.util.List<StorageAclEntity> entities = new java.util.ArrayList<>();
        for (ClaimedRegistration r : registrations) {
            validatePendingArguments(r.fileKey(), r.ownerId(), r.scope(), r.contentType(), Duration.ofHours(1));
            validateClaimArguments(r.fileKey(), r.ownerId(), r.scope(), r.parent(), r.binding());
            entities.add(StorageAclEntity.builder()
                    .fileKey(r.fileKey())
                    .ownerId(r.ownerId())
                    .scopeType(r.scope().type())
                    .scopeKey(r.scope().scopeKey())
                    .aclMode(StorageAclMode.CONTENT_BOUND)
                    .contentType(r.contentType())
                    .parentContentReferenceType(r.parent().type())
                    .parentContentReferenceKey(r.parent().key())
                    .attachmentBindingType(r.binding().type())
                    .attachmentBindingKey(r.binding().key())
                    .status(StorageAclStatus.CLAIMED)
                    .expiresAt(expiresAt)
                    .build());
        }
        repository.saveAll(entities);
    }

    /** {@link #registerClaimed} の 1 件分。 */
    public record ClaimedRegistration(String fileKey, Long ownerId, StorageAclScope scope, String contentType,
                                      StorageAclContentReference parent, StorageAclAttachmentBinding binding) {
    }

    /**
     * 添付束縛を DB 条件付き更新で確定する。同一束縛だけは post-condition で冪等成功とする。
     */
    @Transactional
    public void claimPending(String fileKey, Long ownerId, StorageAclScope scope,
                             StorageAclContentReference parentContentReference,
                             StorageAclAttachmentBinding binding) {
        validateClaimArguments(fileKey, ownerId, scope, parentContentReference, binding);
        Instant now = Instant.now(clock);
        if (repository.claimPending(fileKey, ownerId, scope.type().name(), scope.scopeKey(),
                parentContentReference.type(), parentContentReference.key(), binding.type(), binding.key()) == 1) {
            return;
        }
        StorageAclEntity acl = repository.findByFileKey(fileKey)
                .orElseThrow(() -> new BusinessException(StorageErrorCode.ACL_NOT_FOUND));
        if (!isOwnedBy(acl, ownerId, scope, parentContentReference)) {
            throw new BusinessException(StorageErrorCode.ACL_NOT_FOUND);
        }
        if (isSameClaim(acl, parentContentReference, binding)) {
            return;
        }
        if (!acl.getExpiresAt().isAfter(now)) {
            throw new BusinessException(StorageErrorCode.ACL_CLAIM_CONFLICT);
        }
        throw new BusinessException(StorageErrorCode.ACL_CLAIM_CONFLICT);
    }

    /**
     * 保留中（PENDING）の ACL が、この持ち主・スコープ・親のものであり期限内であることを確かめ、
     * 発行時に登録したコンテンツ種別を返す（CMP-261227-0758）。状態は変えない。
     *
     * <p>実体を確定キーへコピーする前の照合用。束縛は {@link #claimPendingAs} が改めて条件付き更新で確定する。</p>
     *
     * @throws BusinessException 台帳に無い・持ち主やスコープや親が違う（{@code ACL_NOT_FOUND}）／
     *                           束縛済み・期限切れ（{@code ACL_CLAIM_CONFLICT}）
     */
    @Transactional(readOnly = true)
    public String requirePendingContentType(String fileKey, Long ownerId, StorageAclScope scope,
                                            StorageAclContentReference parentContentReference) {
        StorageAclEntity acl = repository.findByFileKey(fileKey)
                // 台帳の照合順序は大文字小文字を区別しないことがあるので、キーは Java 側で厳密に一致させる
                .filter(found -> found.getFileKey().equals(fileKey))
                .filter(found -> isOwnedBy(found, ownerId, scope, parentContentReference))
                .orElseThrow(() -> new BusinessException(StorageErrorCode.ACL_NOT_FOUND));
        if (acl.getStatus() != StorageAclStatus.PENDING || !acl.getExpiresAt().isAfter(Instant.now(clock))) {
            throw new BusinessException(StorageErrorCode.ACL_CLAIM_CONFLICT);
        }
        return acl.getContentType();
    }

    /**
     * 一時キーの保留 ACL を添付へ束縛し、同じ取引でキーを確定キーへ付け替える（CMP-261227-0758）。
     *
     * <p>アップロード用の署名 URL が指す一時キーと、配布する確定キーを分ける機能のためのもの。
     * 付け替えはストレージパス移行と同じ {@link StorageAclRepository#moveFileKey}（この添付への束縛だけを動かす）を使う。</p>
     */
    @Transactional
    public void claimPendingAs(String temporaryKey, String confirmedKey, Long ownerId, StorageAclScope scope,
                               StorageAclContentReference parentContentReference,
                               StorageAclAttachmentBinding binding) {
        if (confirmedKey == null || confirmedKey.isBlank()) {
            throw new BusinessException(StorageErrorCode.ACL_INVALID_REQUEST);
        }
        claimPending(temporaryKey, ownerId, scope, parentContentReference, binding);
        if (repository.moveFileKey(temporaryKey, confirmedKey, binding.type(),
                java.util.List.of(binding.key())) != 1) {
            throw new BusinessException(StorageErrorCode.ACL_CLAIM_CONFLICT);
        }
    }

    /**
     * 認可済みの添付束縛だけを失効させる。同じ束縛の再送だけは冪等成功とする。
     *
     * <p>呼出元の添付削除と同一トランザクションに参加させるため、REQUIRES_NEW にしない。
     * 実体の削除が必要なドメインは commit 後に行うこと。実体削除に失敗しても REVOKED は
     * 巻き戻らず、署名 URL を再発行できない。既に発行した URL の失効は有効期限に従う。</p>
     */
    @Transactional
    public void releaseClaimed(String fileKey, StorageAclAttachmentBinding binding) {
        if (fileKey == null || fileKey.isBlank() || binding == null) {
            throw new BusinessException(StorageErrorCode.ACL_INVALID_REQUEST);
        }
        if (repository.releaseClaimed(fileKey, binding.type(), binding.key()) == 1
                || repository.findReleasedFileKey(fileKey, binding.type(), binding.key()).isPresent()) {
            return;
        }
        throw new BusinessException(StorageErrorCode.ACL_NOT_FOUND);
    }

    private static boolean isOwnedBy(StorageAclEntity acl, Long ownerId, StorageAclScope scope,
                                     StorageAclContentReference parentContentReference) {
        return ownerId.equals(acl.getOwnerId()) && scope.type() == acl.getScopeType()
                && scope.scopeKey().equals(acl.getScopeKey())
                && parentContentReference.type().equals(acl.getParentContentReferenceType())
                && parentContentReference.key().equals(acl.getParentContentReferenceKey());
    }

    private boolean isSameClaim(StorageAclEntity acl, StorageAclContentReference parentContentReference,
                                StorageAclAttachmentBinding binding) {
        return parentContentReference.type().equals(acl.getParentContentReferenceType())
                && parentContentReference.key().equals(acl.getParentContentReferenceKey())
                && acl.getStatus() == StorageAclStatus.CLAIMED
                && binding.type().equals(acl.getAttachmentBindingType())
                && binding.key().equals(acl.getAttachmentBindingKey());
    }

    private void validatePendingArguments(String fileKey, Long ownerId, StorageAclScope scope, String contentType,
                                          Duration ttl) {
        if (fileKey == null || fileKey.isBlank() || ownerId == null || ownerId <= 0 || scope == null
                || contentType == null || contentType.isBlank() || ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new BusinessException(StorageErrorCode.ACL_INVALID_REQUEST);
        }
        if ((scope.type() == StorageAclScopeType.PERSONAL || scope.type() == StorageAclScopeType.PUBLIC)
                && !scope.scopeKey().equals(String.valueOf(ownerId))) {
            throw new BusinessException(StorageErrorCode.ACL_INVALID_REQUEST);
        }
    }

    private void validateClaimArguments(String fileKey, Long ownerId, StorageAclScope scope,
                                        StorageAclContentReference parentContentReference,
                                        StorageAclAttachmentBinding binding) {
        if (fileKey == null || fileKey.isBlank() || ownerId == null || ownerId <= 0 || scope == null
                || parentContentReference == null || binding == null) {
            throw new BusinessException(StorageErrorCode.ACL_INVALID_REQUEST);
        }
        if ((scope.type() == StorageAclScopeType.PERSONAL || scope.type() == StorageAclScopeType.PUBLIC)
                && !scope.scopeKey().equals(String.valueOf(ownerId))) {
            throw new BusinessException(StorageErrorCode.ACL_INVALID_REQUEST);
        }
    }

    private StorageAclScope legacyScope(String scopeType, Long scopeId, Long ownerId) {
        if (scopeType == null || scopeId == null) {
            throw new BusinessException(StorageErrorCode.ACL_INVALID_REQUEST);
        }
        try {
            return switch (StorageAclScopeType.valueOf(scopeType)) {
                case TEAM -> StorageAclScope.team(scopeId);
                case ORGANIZATION -> StorageAclScope.organization(scopeId);
                case TOURNAMENT -> StorageAclScope.tournament(scopeId);
                case TOURNAMENT_DIVISION -> StorageAclScope.tournamentDivision(scopeId);
                case PERSONAL -> StorageAclScope.personal(ownerId);
                case PUBLIC -> StorageAclScope.publicFor(ownerId);
                case VILLAGE -> throw new BusinessException(StorageErrorCode.ACL_INVALID_REQUEST);
            };
        } catch (IllegalArgumentException exception) {
            throw new BusinessException(StorageErrorCode.ACL_INVALID_REQUEST, exception);
        }
    }
}
