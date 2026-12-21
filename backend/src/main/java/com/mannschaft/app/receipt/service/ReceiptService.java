package com.mannschaft.app.receipt.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.receipt.ReceiptArchiveKind;
import com.mannschaft.app.receipt.ReceiptErrorCode;
import com.mannschaft.app.receipt.ReceiptMapper;
import com.mannschaft.app.receipt.ReceiptPdfGenerator;
import com.mannschaft.app.receipt.ReceiptPdfStatus;
import com.mannschaft.app.receipt.ReceiptScopeType;
import com.mannschaft.app.receipt.ReceiptStatus;
import com.mannschaft.app.receipt.dto.BulkCreateReceiptRequest;
import com.mannschaft.app.receipt.dto.BulkResultResponse;
import com.mannschaft.app.receipt.dto.BulkVoidReceiptRequest;
import com.mannschaft.app.receipt.dto.BulkVoidResultResponse;
import com.mannschaft.app.receipt.dto.CreateReceiptRequest;
import com.mannschaft.app.receipt.dto.ReceiptPreviewResponse;
import com.mannschaft.app.receipt.dto.ReceiptResponse;
import com.mannschaft.app.receipt.dto.ReceiptSummaryResponse;
import com.mannschaft.app.receipt.dto.ReissueReceiptRequest;
import com.mannschaft.app.receipt.dto.SendEmailRequest;
import com.mannschaft.app.receipt.dto.SendEmailResponse;
import com.mannschaft.app.receipt.dto.VoidReceiptRequest;
import com.mannschaft.app.receipt.entity.ReceiptEntity;
import com.mannschaft.app.receipt.entity.ReceiptIssuerSettingsEntity;
import com.mannschaft.app.receipt.entity.ReceiptLineItemEntity;
import com.mannschaft.app.receipt.repository.ReceiptIssuerSettingsRepository;
import com.mannschaft.app.receipt.repository.ReceiptLineItemRepository;
import com.mannschaft.app.receipt.repository.ReceiptRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 領収書サービス。領収書の発行・無効化・検索を担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ReceiptService {

    private final ReceiptRepository receiptRepository;
    private final ReceiptLineItemRepository lineItemRepository;
    private final ReceiptIssuerSettingsRepository issuerSettingsRepository;
    private final ReceiptMapper receiptMapper;
    private final ReceiptPdfGenerator pdfGenerator;
    private final NameResolverService nameResolverService;
    private final MemberPaymentRepository memberPaymentRepository;
    private final AccessControlService accessControlService;
    private final ReceiptPdfArchiveService pdfArchiveService;

    /**
     * 領収書を発行する。
     * 認可: 発行先スコープの ADMIN と RECEIPT_MANAGE を委譲された DEPUTY_ADMIN のみ（CMP-261208-1107）発行可能。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param userId    発行者ユーザーID
     * @param request   発行リクエスト
     * @return 発行された領収書レスポンス
     */
    @Transactional
    public ReceiptResponse createReceipt(ReceiptScopeType scopeType, Long scopeId,
                                         Long userId, CreateReceiptRequest request) {
        ReceiptManageAccessGuard.requireManage(accessControlService, userId, scopeType, scopeId);

        ReceiptIssuerSettingsEntity settings = issuerSettingsRepository
                .findByScopeTypeAndScopeIdForUpdate(scopeType, scopeId)
                .orElseThrow(() -> new BusinessException(ReceiptErrorCode.ISSUER_SETTINGS_NOT_CONFIGURED));

        ReceiptStatus status = request.getStatus() != null
                ? EnumInputParser.parse(ReceiptStatus.class, request.getStatus(), "status")
                : ReceiptStatus.ISSUED;

        // 税額計算
        BigDecimal amount = request.getAmount();
        BigDecimal taxRate = request.getTaxRate() != null ? request.getTaxRate() : new BigDecimal("10.00");
        BigDecimal taxAmount = calculateTaxAmount(amount, taxRate);
        BigDecimal amountExclTax = amount.subtract(taxAmount);

        // 領収書番号の採番（ISSUED の場合のみ）
        String receiptNumber = null;
        if (status == ReceiptStatus.ISSUED) {
            int num = settings.incrementReceiptNumber(1);
            receiptNumber = formatReceiptNumber(settings.getReceiptNumberPrefix(), num);
            issuerSettingsRepository.save(settings);
        }

        // 受領者名の解決
        String recipientName = request.getRecipientName();
        if (recipientName == null || recipientName.isBlank()) {
            if (request.getRecipientUserId() == null) {
                throw new BusinessException(ReceiptErrorCode.RECIPIENT_NAME_REQUIRED);
            }
            recipientName = nameResolverService.resolveUserDisplayName(request.getRecipientUserId());
        }

        ReceiptEntity receipt = ReceiptEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .status(status)
                .receiptNumber(receiptNumber)
                .memberPaymentId(request.getMemberPaymentId())
                .recipientUserId(request.getRecipientUserId())
                .recipientName(recipientName)
                .recipientPostalCode(request.getRecipientPostalCode())
                .recipientAddress(request.getRecipientAddress())
                .issuerName(settings.getIssuerName())
                .issuerPostalCode(settings.getPostalCode())
                .issuerAddress(settings.getAddress())
                .issuerPhone(settings.getPhone())
                .isQualifiedInvoice(settings.getIsQualifiedInvoicer())
                .invoiceRegistrationNumber(
                        Boolean.TRUE.equals(settings.getIsQualifiedInvoicer())
                                ? settings.getInvoiceRegistrationNumber() : null)
                .description(request.getDescription() != null ? request.getDescription() : "")
                .amount(amount)
                .taxRate(taxRate)
                .taxAmount(taxAmount)
                .amountExclTax(amountExclTax)
                .paymentMethodLabel(request.getPaymentMethodLabel())
                .paymentDate(request.getPaymentDate() != null ? request.getPaymentDate() : LocalDate.now())
                .issuedAt(LocalDateTime.now())
                .issuedBy(userId)
                .scheduleId(request.getScheduleId())
                .build();

        ReceiptEntity saved = receiptRepository.save(receipt);

        // 明細行の保存
        List<ReceiptLineItemEntity> lineItems = new ArrayList<>();
        if (request.getLineItems() != null && !request.getLineItems().isEmpty()) {
            validateLineItems(request.getLineItems(), amount);
            for (int i = 0; i < request.getLineItems().size(); i++) {
                CreateReceiptRequest.LineItemRequest item = request.getLineItems().get(i);
                BigDecimal itemTaxAmount = calculateTaxAmount(item.getAmount(), item.getTaxRate());
                ReceiptLineItemEntity lineItem = ReceiptLineItemEntity.builder()
                        .receiptId(saved.getId())
                        .description(item.getDescription())
                        .amount(item.getAmount())
                        .taxRate(item.getTaxRate())
                        .taxAmount(itemTaxAmount)
                        .amountExclTax(item.getAmount().subtract(itemTaxAmount))
                        .sortOrder(i)
                        .build();
                lineItems.add(lineItem);
            }
            lineItemRepository.saveAll(lineItems);
        }

        // 重複チェック警告
        List<ReceiptResponse.WarningResponse> warnings = checkDuplicateWarnings(request.getMemberPaymentId());

        log.info("領収書発行: receiptId={}, receiptNumber={}, amount={}", saved.getId(), receiptNumber, amount);

        return buildReceiptResponse(saved, lineItems, warnings);
    }

    /** 呼び出し元が認可・受領者の確定を済ませた手動発行。取引は呼び出し元が管理する。 */
    ReceiptResponse createManualReceipt(ReceiptScopeType scopeType, Long scopeId, Long userId,
                                        com.mannschaft.app.receipt.dto.ManualIssueReceiptRequest request,
                                        String recipientName, ReceiptIssuerSettingsEntity settings) {
        BigDecimal taxRate = new BigDecimal("10.00");
        BigDecimal taxAmount = calculateTaxAmount(request.amount(), taxRate);
        int number = settings.incrementReceiptNumber(1);
        issuerSettingsRepository.save(settings);
        LocalDateTime issuedAt = LocalDateTime.ofInstant(Instant.now(), UserZoneLocalDateTimeParser.SERVER_ZONE);
        ReceiptEntity receipt = ReceiptEntity.builder()
                .scopeType(scopeType).scopeId(scopeId).status(ReceiptStatus.ISSUED)
                .receiptNumber(formatReceiptNumber(settings.getReceiptNumberPrefix(), number))
                .recipientUserId(request.recipientUserId()).recipientName(recipientName)
                .recipientPostalCode(request.recipientPostalCode()).recipientAddress(request.recipientAddress())
                .issuerName(settings.getIssuerName()).issuerPostalCode(settings.getPostalCode())
                .issuerAddress(settings.getAddress()).issuerPhone(settings.getPhone())
                .isQualifiedInvoice(settings.getIsQualifiedInvoicer())
                .invoiceRegistrationNumber(Boolean.TRUE.equals(settings.getIsQualifiedInvoicer())
                        ? settings.getInvoiceRegistrationNumber() : null)
                .description(request.description() != null ? request.description() : "")
                .amount(request.amount()).taxRate(taxRate).taxAmount(taxAmount)
                .amountExclTax(request.amount().subtract(taxAmount))
                .paymentDate(issuedAt.toLocalDate()).issuedAt(issuedAt).issuedBy(userId).build();
        return buildReceiptResponse(receiptRepository.save(receipt), Collections.emptyList(), Collections.emptyList());
    }

    /**
     * 領収書を一括発行する。
     * 認可: 発行先スコープの ADMIN と RECEIPT_MANAGE を委譲された DEPUTY_ADMIN のみ（CMP-261208-1107）発行可能。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param userId    発行者ユーザーID
     * @param request   一括発行リクエスト
     * @return 一括発行結果レスポンス
     */
    @Transactional
    public BulkResultResponse bulkCreateReceipts(ReceiptScopeType scopeType, Long scopeId,
                                                  Long userId, BulkCreateReceiptRequest request) {
        ReceiptManageAccessGuard.requireManage(accessControlService, userId, scopeType, scopeId);

        if (request.getMemberPaymentIds().size() > 50) {
            throw new BusinessException(ReceiptErrorCode.BULK_LIMIT_EXCEEDED);
        }

        ReceiptIssuerSettingsEntity settings = issuerSettingsRepository
                .findByScopeTypeAndScopeIdForUpdate(scopeType, scopeId)
                .orElseThrow(() -> new BusinessException(ReceiptErrorCode.ISSUER_SETTINGS_NOT_CONFIGURED));

        int startNum = settings.incrementReceiptNumber(request.getMemberPaymentIds().size());
        issuerSettingsRepository.save(settings);

        List<BulkResultResponse.IssuedReceipt> issuedReceipts = new ArrayList<>();
        int currentNum = startNum;

        for (Long paymentId : request.getMemberPaymentIds()) {
            String receiptNumber = formatReceiptNumber(settings.getReceiptNumberPrefix(), currentNum++);

            // member_payments から支払い情報を取得
            MemberPaymentEntity memberPayment = memberPaymentRepository.findById(paymentId)
                    .orElseThrow(() -> new BusinessException(ReceiptErrorCode.RECEIPT_NOT_FOUND));

            String recipientName = nameResolverService.resolveUserDisplayName(memberPayment.getUserId());
            BigDecimal amount = memberPayment.getAmountPaid();
            BigDecimal taxRate = new BigDecimal("10.00");
            BigDecimal taxAmount = amount.multiply(taxRate).divide(new BigDecimal("110"), 0, java.math.RoundingMode.HALF_UP);
            BigDecimal amountExclTax = amount.subtract(taxAmount);
            LocalDate paymentDate = memberPayment.getPaidAt() != null
                    ? memberPayment.getPaidAt().toLocalDate() : LocalDate.now();

            ReceiptEntity receipt = ReceiptEntity.builder()
                    .scopeType(scopeType)
                    .scopeId(scopeId)
                    .status(ReceiptStatus.ISSUED)
                    .receiptNumber(receiptNumber)
                    .memberPaymentId(paymentId)
                    .recipientName(recipientName)
                    .issuerName(settings.getIssuerName())
                    .issuerPostalCode(settings.getPostalCode())
                    .issuerAddress(settings.getAddress())
                    .issuerPhone(settings.getPhone())
                    .isQualifiedInvoice(settings.getIsQualifiedInvoicer())
                    .invoiceRegistrationNumber(
                            Boolean.TRUE.equals(settings.getIsQualifiedInvoicer())
                                    ? settings.getInvoiceRegistrationNumber() : null)
                    .description(request.getDescription() != null ? request.getDescription() : "")
                    .amount(amount)
                    .taxRate(taxRate)
                    .taxAmount(taxAmount)
                    .amountExclTax(amountExclTax)
                    .paymentDate(paymentDate)
                    .issuedAt(LocalDateTime.now())
                    .issuedBy(userId)
                    .build();

            ReceiptEntity saved = receiptRepository.save(receipt);
            issuedReceipts.add(BulkResultResponse.IssuedReceipt.builder()
                    .id(saved.getId())
                    .receiptNumber(receiptNumber)
                    .recipientName(saved.getRecipientName())
                    .amount(saved.getAmount())
                    .build());
        }

        log.info("領収書一括発行: scopeType={}, scopeId={}, count={}",
                scopeType, scopeId, issuedReceipts.size());

        return BulkResultResponse.builder()
                .issuedCount(issuedReceipts.size())
                .skippedCount(0)
                .receipts(issuedReceipts)
                .build();
    }

    /**
     * 領収書を無効化する。
     * 認可: 領収書が実在するスコープ（entity由来。path/requestのscopeIdを鵜呑みにしない）の
     * ADMIN のみ無効化可能（SYSTEM_ADMIN 資格だけでは許可しない）。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param receiptId 領収書ID
     * @param userId    無効化したユーザーID
     * @param request   無効化リクエスト
     * @return 無効化後の領収書レスポンス
     */
    @Transactional
    public ReceiptResponse voidReceipt(ReceiptScopeType scopeType, Long scopeId,
                                       Long receiptId, Long userId, VoidReceiptRequest request) {
        // 入力スコープの ADMIN 判定を先に行い、通過後に ID とスコープを束縛して領収書行を排他ロックで読む
        // （権限のない者が正当な処理のロック待ちに並ばない・不在 ID でも実在 ID と同じ 403 にする）。
        // 承認と同じ行ロック規約にし、ロック取得後の状態で再判定する。ロックなしで読むと、並行する承認が採番した
        // 領収書番号を、承認前の状態で読んだエンティティの保存が上書きし得る（PR #3605 3回目検分 P1）。
        if (!accessControlService.isAdmin(userId, scopeId, scopeType.name())) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        ReceiptEntity receipt = receiptRepository.findByIdAndScopeTypeAndScopeIdForUpdate(receiptId, scopeType, scopeId)
                .orElseThrow(() -> new BusinessException(ReceiptErrorCode.RECEIPT_NOT_FOUND));

        if (receipt.isVoided()) {
            throw new BusinessException(ReceiptErrorCode.ALREADY_VOIDED);
        }

        receipt.voidReceipt(userId, request.getReason());
        ReceiptEntity saved = receiptRepository.save(receipt);

        List<ReceiptLineItemEntity> lineItems = lineItemRepository.findByReceiptIdOrderBySortOrderAsc(receiptId);
        log.info("領収書無効化: receiptId={}, receiptNumber={}, reason={}",
                receiptId, receipt.getReceiptNumber(), request.getReason());

        return buildReceiptResponse(saved, lineItems, Collections.emptyList());
    }

    /**
     * 領収書を一括無効化する。
     * 認可: 指定スコープの ADMIN のみ無効化可能（SYSTEM_ADMIN 資格だけでは許可しない）。
     * 個々の領収書は {@code findByIdAndScopeTypeAndScopeIdForUpdate}（ID 昇順に行ロック）でスコープ一致するもののみ対象となるため、
     * 別スコープの領収書IDを紛れ込ませても無効化されない（BOLA遮断）。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param userId    無効化したユーザーID
     * @param request   一括無効化リクエスト
     * @return 一括無効化結果レスポンス
     */
    @Transactional
    public BulkVoidResultResponse bulkVoidReceipts(ReceiptScopeType scopeType, Long scopeId,
                                                    Long userId, BulkVoidReceiptRequest request) {
        if (!accessControlService.isAdmin(userId, scopeId, scopeType.name())) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }

        if (request.getReceiptIds().size() > 50) {
            throw new BusinessException(ReceiptErrorCode.BULK_LIMIT_EXCEEDED);
        }

        int voidedCount = 0;
        int skippedCount = 0;

        // 単発無効化・承認と同じく領収書行を排他ロックしてから状態を再判定する。複数行を握るため、
        // ロック順を ID 昇順に固定してデッドロックを避ける（重複 ID は 2 件目が無効化済みとして skip される）。
        List<Long> lockOrder = request.getReceiptIds().stream()
                .sorted(Comparator.nullsLast(Comparator.naturalOrder()))
                .toList();
        for (Long id : lockOrder) {
            ReceiptEntity receipt = id == null ? null
                    : receiptRepository.findByIdAndScopeTypeAndScopeIdForUpdate(id, scopeType, scopeId).orElse(null);
            if (receipt == null || receipt.isVoided()) {
                skippedCount++;
                continue;
            }
            receipt.voidReceipt(userId, request.getReason());
            receiptRepository.save(receipt);
            voidedCount++;
        }

        log.info("領収書一括無効化: scopeType={}, scopeId={}, voided={}, skipped={}",
                scopeType, scopeId, voidedCount, skippedCount);

        return new BulkVoidResultResponse(voidedCount, skippedCount);
    }

    /**
     * 下書き領収書を承認する（DRAFT → ISSUED）。
     * 認可: 領収書が実在するスコープ（entity由来）の ADMIN と RECEIPT_MANAGE を委譲された DEPUTY_ADMIN のみ（CMP-261208-1107）承認可能。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param receiptId 領収書ID
     * @param userId    承認者ユーザーID
     * @return 承認後の領収書レスポンス
     */
    @Transactional
    public ReceiptResponse approveReceipt(ReceiptScopeType scopeType, Long scopeId,
                                           Long receiptId, Long userId) {
        // 状態確認（DRAFT か）と承認・採番を原子的にするため、領収書行を排他ロックで読む。
        // ロックなしで読むと、同じ下書きへの並行承認が両方とも DRAFT と判定し、発行者設定のロック待ちの後に
        // 2 回採番して、先に返した領収書番号を後続が上書きする（PR #3605 再検分 P1）。
        // ロック順は 領収書行 → 発行者設定行（findByScopeTypeAndScopeIdForUpdate）で固定する。
        // 認可は入力スコープで先に行い、通過後に ID とスコープを束縛して行ロックを取る（権限のない要求が
        // 正当な処理のロック待ちに並ばない・不在 ID でも実在 ID と同じ 403。PR #3605 3回目検分 P2）。
        ReceiptManageAccessGuard.requireManage(accessControlService, userId, scopeType, scopeId);
        ReceiptEntity receipt = receiptRepository.findByIdAndScopeTypeAndScopeIdForUpdate(receiptId, scopeType, scopeId)
                .orElseThrow(() -> new BusinessException(ReceiptErrorCode.RECEIPT_NOT_FOUND));

        // ロック取得後の状態で再判定する。並行する無効化が先に確定した下書きは承認・採番しない。
        if (receipt.isVoided()) {
            throw new BusinessException(ReceiptErrorCode.ALREADY_VOIDED);
        }
        if (receipt.getStatus() != ReceiptStatus.DRAFT) {
            throw new BusinessException(ReceiptErrorCode.NOT_DRAFT);
        }

        ReceiptIssuerSettingsEntity settings = issuerSettingsRepository
                .findByScopeTypeAndScopeIdForUpdate(scopeType, scopeId)
                .orElseThrow(() -> new BusinessException(ReceiptErrorCode.ISSUER_SETTINGS_NOT_CONFIGURED));

        int num = settings.incrementReceiptNumber(1);
        String receiptNumber = formatReceiptNumber(settings.getReceiptNumberPrefix(), num);
        issuerSettingsRepository.save(settings);

        receipt.assignReceiptNumber(receiptNumber);
        receipt.approve();
        ReceiptEntity saved = receiptRepository.save(receipt);

        List<ReceiptLineItemEntity> lineItems = lineItemRepository.findByReceiptIdOrderBySortOrderAsc(receiptId);

        log.info("領収書承認: receiptId={}, receiptNumber={}", receiptId, receiptNumber);

        return buildReceiptResponse(saved, lineItems, Collections.emptyList());
    }

    /**
     * 発行前プレビューを取得する。
     * 認可: 発行先スコープの ADMIN と RECEIPT_MANAGE を委譲された DEPUTY_ADMIN のみ（CMP-261208-1107）実行可能（発行フローの一部）。
     *
     * @param scopeType     スコープ種別
     * @param scopeId       スコープID
     * @param actorUserId   操作者ユーザーID
     * @param request       発行リクエスト（プレビュー用）
     * @return プレビューレスポンス
     */
    public ReceiptPreviewResponse previewReceipt(ReceiptScopeType scopeType, Long scopeId,
                                                  Long actorUserId, CreateReceiptRequest request) {
        ReceiptManageAccessGuard.requireManage(accessControlService, actorUserId, scopeType, scopeId);

        ReceiptIssuerSettingsEntity settings = issuerSettingsRepository
                .findByScopeTypeAndScopeId(scopeType, scopeId)
                .orElseThrow(() -> new BusinessException(ReceiptErrorCode.ISSUER_SETTINGS_NOT_CONFIGURED));

        BigDecimal amount = request.getAmount();
        BigDecimal taxRate = request.getTaxRate() != null ? request.getTaxRate() : new BigDecimal("10.00");
        BigDecimal taxAmount = calculateTaxAmount(amount, taxRate);
        BigDecimal amountExclTax = amount.subtract(taxAmount);

        String receiptNumber = formatReceiptNumber(
                settings.getReceiptNumberPrefix(), settings.getNextReceiptNumber());

        List<ReceiptResponse.WarningResponse> warnings = checkDuplicateWarnings(request.getMemberPaymentId());

        return ReceiptPreviewResponse.builder()
                .receiptNumber(receiptNumber)
                .recipientName(request.getRecipientName())
                .recipientPostalCode(request.getRecipientPostalCode())
                .recipientAddress(request.getRecipientAddress())
                .issuerName(settings.getIssuerName())
                .issuerPostalCode(settings.getPostalCode())
                .issuerAddress(settings.getAddress())
                .isQualifiedInvoice(settings.getIsQualifiedInvoicer())
                .invoiceRegistrationNumber(
                        Boolean.TRUE.equals(settings.getIsQualifiedInvoicer())
                                ? settings.getInvoiceRegistrationNumber() : null)
                .description(request.getDescription())
                .amount(amount)
                .taxRate(taxRate)
                .taxAmount(taxAmount)
                .amountExclTax(amountExclTax)
                .paymentDate(request.getPaymentDate())
                .sealStamp(request.getSealStamp())
                .warnings(warnings)
                .build();
    }

    /**
     * 無効化済み領収書のデータを流用して再発行プレビューを取得する。
     * 認可: 元領収書が実在するスコープ（entity由来）の ADMIN と RECEIPT_MANAGE を委譲された DEPUTY_ADMIN のみ（CMP-261208-1107）実行可能。
     *
     * @param scopeType     スコープ種別
     * @param scopeId       スコープID
     * @param receiptId     元の領収書ID
     * @param actorUserId   操作者ユーザーID
     * @param request       再発行リクエスト
     * @return プレビューレスポンス
     */
    public ReceiptPreviewResponse reissuePreview(ReceiptScopeType scopeType, Long scopeId,
                                                  Long receiptId, Long actorUserId, ReissueReceiptRequest request) {
        ReceiptEntity original = findReceiptOrThrow(scopeType, scopeId, receiptId);
        ReceiptManageAccessGuard.requireManage(accessControlService, actorUserId, original.getScopeType(), original.getScopeId());

        if (!original.isVoided()) {
            throw new BusinessException(ReceiptErrorCode.NOT_VOIDED);
        }

        ReceiptIssuerSettingsEntity settings = issuerSettingsRepository
                .findByScopeTypeAndScopeId(scopeType, scopeId)
                .orElseThrow(() -> new BusinessException(ReceiptErrorCode.ISSUER_SETTINGS_NOT_CONFIGURED));

        BigDecimal amount = request.getAmount() != null ? request.getAmount() : original.getAmount();
        BigDecimal taxRate = request.getTaxRate() != null ? request.getTaxRate() : original.getTaxRate();
        BigDecimal taxAmount = calculateTaxAmount(amount, taxRate);
        BigDecimal amountExclTax = amount.subtract(taxAmount);
        String description = request.getDescription() != null
                ? request.getDescription() : original.getDescription();

        String receiptNumber = formatReceiptNumber(
                settings.getReceiptNumberPrefix(), settings.getNextReceiptNumber());

        return ReceiptPreviewResponse.builder()
                .receiptNumber(receiptNumber)
                .recipientName(original.getRecipientName())
                .recipientPostalCode(original.getRecipientPostalCode())
                .recipientAddress(original.getRecipientAddress())
                .issuerName(settings.getIssuerName())
                .issuerPostalCode(settings.getPostalCode())
                .issuerAddress(settings.getAddress())
                .isQualifiedInvoice(settings.getIsQualifiedInvoicer())
                .invoiceRegistrationNumber(
                        Boolean.TRUE.equals(settings.getIsQualifiedInvoicer())
                                ? settings.getInvoiceRegistrationNumber() : null)
                .description(description)
                .amount(amount)
                .taxRate(taxRate)
                .taxAmount(taxAmount)
                .amountExclTax(amountExclTax)
                .paymentDate(original.getPaymentDate())
                .sealStamp(original.getSealStampLogId() != null)
                .reissueSourceId(original.getId())
                .reissueSourceReceiptNumber(original.getReceiptNumber())
                .warnings(Collections.emptyList())
                .build();
    }

    /**
     * 領収書詳細を取得する。認可はTX外のReceiptManagementReadFacadeが担う。
     *
     * @param scopeType     スコープ種別
     * @param scopeId       スコープID
     * @param receiptId     領収書ID
     * @return 領収書レスポンス
     */
    public ReceiptResponse getReceipt(ReceiptScopeType scopeType, Long scopeId, Long receiptId) {
        ReceiptEntity receipt = findReceiptOrThrow(scopeType, scopeId, receiptId);
        List<ReceiptLineItemEntity> lineItems = lineItemRepository.findByReceiptIdOrderBySortOrderAsc(receiptId);
        return buildReceiptResponse(receipt, lineItems, Collections.emptyList());
    }

    /**
     * 発行済み領収書一覧を取得する（{@code /api/v1/admin/receipts} 用、ページネーション対応）。
     * 認可: 指定スコープの ADMIN と RECEIPT_MANAGE を委譲された DEPUTY_ADMIN のみ閲覧可能（CMP-261208-1107。旧: 認可根治戦役 CMP-260917-1350 Phase 1 で ADMIN/DEPUTY_ADMIN）。
     * 組織サイドバーで ADMIN/DEPUTY_ADMIN 限定表示している機能のため、従来の checkMembership
     * （MEMBER も閲覧可能だった）から checkAdminOrAbove へ引き上げた。メンバー本人用の
     * {@code /api/v1/my/receipts}（{@link com.mannschaft.app.receipt.service.ReceiptMyService} 等）
     * は対象外で変更しない。
     *
     * @param scopeType     スコープ種別
     * @param scopeId       スコープID
     * @param page          ページ番号
     * @param size          取得件数
     * @param actorUserId   操作者ユーザーID
     * @return ページネーション付き領収書一覧
     */
    public PagedResponse<ReceiptSummaryResponse> listReceipts(ReceiptScopeType scopeType, Long scopeId,
                                                               int page, int size, Long actorUserId) {
        ReceiptManageAccessGuard.requireManage(accessControlService, actorUserId, scopeType, scopeId);

        Pageable pageable = PageRequest.of(page, size);
        Page<ReceiptEntity> receiptPage = receiptRepository
                .findByScopeTypeAndScopeIdOrderByIssuedAtDesc(scopeType, scopeId, pageable);

        List<ReceiptSummaryResponse> data = receiptMapper.toReceiptSummaryResponseList(receiptPage.getContent());
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                receiptPage.getTotalElements(), page, size, receiptPage.getTotalPages());

        return PagedResponse.of(data, meta);
    }

    /** 認可後に非PII条件で候補を絞り、名前指定時のみ上限を確認してから照合する。 */
    public PagedResponse<ReceiptSummaryResponse> searchReceipts(ReceiptScopeType scopeType, Long scopeId,
            int page, int size, String recipientName, LocalDate issuedFrom, LocalDate issuedTo,
            BigDecimal amountMin, BigDecimal amountMax, Boolean voided) {
        if ((issuedFrom != null && issuedTo != null && issuedFrom.isAfter(issuedTo))
                || (amountMin != null && amountMin.signum() < 0)
                || (amountMax != null && amountMax.signum() < 0)
                || (amountMin != null && amountMax != null && amountMin.compareTo(amountMax) > 0)) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        Pageable pageable = PageRequests.of(page, size);
        int pageSize = pageable.getPageSize();
        LocalDateTime from = issuedFrom == null ? null : issuedFrom.atStartOfDay();
        LocalDateTime to = issuedTo == null ? null : issuedTo.atTime(23, 59, 59, 999_999_000);
        String name = recipientName == null ? "" : recipientName.strip();
        if (name.isEmpty()) {
            Page<ReceiptEntity> result = receiptRepository.findSearchPage(scopeType, scopeId, from, to,
                    amountMin, amountMax, voided, pageable);
            return PagedResponse.of(receiptMapper.toReceiptSummaryResponseList(result.getContent()),
                    new PagedResponse.PageMeta(result.getTotalElements(), page, pageSize, result.getTotalPages()));
        }
        final int candidateLimit = 500;
        int candidatePageSize = candidateLimit + 1;
        List<Long> ids = receiptRepository.findSearchCandidateIds(scopeType, scopeId, from, to,
                amountMin, amountMax, voided, PageRequests.of(0, candidatePageSize, candidatePageSize));
        if (ids.size() > candidateLimit) {
            throw new BusinessException(ReceiptErrorCode.SEARCH_CANDIDATE_LIMIT);
        }
        List<ReceiptEntity> matches = ids.isEmpty() ? List.of() : receiptRepository.findSearchCandidates(scopeType, scopeId, ids)
                .stream().filter(receipt -> receipt.getRecipientName() != null && receipt.getRecipientName().contains(name)).toList();
        int start = (int) Math.min(pageable.getOffset(), matches.size());
        int end = (int) Math.min((long) start + pageSize, matches.size());
        int totalPages = (int) ((matches.size() + (long) pageSize - 1) / pageSize);
        return PagedResponse.of(receiptMapper.toReceiptSummaryResponseList(matches.subList(start, end)),
                new PagedResponse.PageMeta(matches.size(), page, pageSize, totalPages));
    }

    /**
     * 領収書 PDF のバイト配列を取得する（種別指定つき）。
     * 認可はTX外のReceiptManagementReadFacadeが担い、本メソッドは自TXで再取得する。
     *
     * <p>F08.12 §9 是正: 初回取得時に生成 PDF をストレージへ保存し
     * {@code receipt_pdf_archives} に記録する。2 回目以降は再生成せず保存済みの原本を返す
     * （AC-38 / AC-39）。旧実装は {@code updatePdfStorageKey()} の呼び出し元が 0 件で
     * 常に再生成していた。</p>
     *
     * @param kind 明示指定された種別（{@code ORIGINAL} / {@code VOIDED}）。{@code null} の場合は
     *             現在の状態（{@code voided_at}）から解決する（設計書 §3.4.1）
     */
    @Transactional
    public byte[] getReceiptPdf(ReceiptScopeType scopeType, Long scopeId, Long receiptId, ReceiptArchiveKind kind) {
        ReceiptEntity receipt = findReceiptOrThrow(scopeType, scopeId, receiptId);
        List<ReceiptLineItemEntity> lineItems = lineItemRepository.findByReceiptIdOrderBySortOrderAsc(receiptId);

        byte[] pdf = pdfArchiveService.getOrArchive(receipt, lineItems, kind);
        receiptRepository.save(receipt);
        return pdf;
    }

    /**
     * 管理用の詳細・PDF で、入力 scope の認可（{@code ReceiptManagementReadFacade} が先に
     * {@link ReceiptManageAccessGuard#requireManage} で行う）を通った後に、領収書と入力 scope を照合する。
     * 不在・scope 不一致は 404（RECEIPT_002）。権限のない者は照合に届かないため、不在と実在で応答が割れない。
     * 自ドメインの scalar だけを TX 外へ返し、entity を持ち出さない。
     */
    public ReceiptReadScope resolveManagementReadScope(ReceiptScopeType scopeType, Long scopeId, Long receiptId) {
        ReceiptEntity receipt = findReceiptOrThrow(scopeType, scopeId, receiptId);
        return new ReceiptReadScope(receipt.getScopeType(), receipt.getScopeId());
    }

    /** 領収書管理readの認可に必要なscope。 */
    public record ReceiptReadScope(ReceiptScopeType scopeType, Long scopeId) { }

    /**
     * 領収書メールを送信する。
     * 認可: 領収書が実在するスコープ（entity由来）の ADMIN と RECEIPT_MANAGE を委譲された DEPUTY_ADMIN のみ（CMP-261208-1107）送信可能。
     *
     * @param scopeType     スコープ種別
     * @param scopeId       スコープID
     * @param receiptId     領収書ID
     * @param actorUserId   操作者ユーザーID
     * @param request       メール送信リクエスト
     * @return メール送信結果レスポンス
     */
    @Transactional
    public SendEmailResponse sendEmail(ReceiptScopeType scopeType, Long scopeId,
                                        Long receiptId, Long actorUserId, SendEmailRequest request) {
        ReceiptEntity receipt = findReceiptOrThrow(scopeType, scopeId, receiptId);
        ReceiptManageAccessGuard.requireManage(accessControlService, actorUserId, receipt.getScopeType(), receipt.getScopeId());

        String email = request.getEmail();
        if ((email == null || email.isBlank()) && receipt.getRecipientUserId() == null) {
            throw new BusinessException(ReceiptErrorCode.EMAIL_REQUIRED_FOR_EXTERNAL);
        }

        // メール送信はApplicationEvent経由で非同期処理
        // NOTE: JavaMailSender統合後にEmailSendingServiceで実際の送信を実装
        log.info("領収書メール送信キュー追加: receiptId={}, email={}", receiptId, email);

        return new SendEmailResponse(receiptId, email, "QUEUED");
    }

    /**
     * 領収書エンティティを取得する。存在しない場合は例外をスローする。
     */
    ReceiptEntity findReceiptOrThrow(ReceiptScopeType scopeType, Long scopeId, Long receiptId) {
        return receiptRepository.findByIdAndScopeTypeAndScopeId(receiptId, scopeType, scopeId)
                .orElseThrow(() -> new BusinessException(ReceiptErrorCode.RECEIPT_NOT_FOUND));
    }

    /**
     * 税込金額から税額を計算する（1円未満切り捨て）。
     * tax_amount = FLOOR(amount * tax_rate / (100 + tax_rate))
     */
    private BigDecimal calculateTaxAmount(BigDecimal amount, BigDecimal taxRate) {
        if (amount == null || taxRate == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal hundred = new BigDecimal("100");
        return amount.multiply(taxRate)
                .divide(hundred.add(taxRate), 0, RoundingMode.DOWN);
    }

    /**
     * 領収書番号をフォーマットする。
     */
    private String formatReceiptNumber(String prefix, int number) {
        String paddedNumber = String.format("%05d", number);
        return (prefix != null ? prefix : "") + paddedNumber;
    }

    /**
     * 重複発行チェックを行い、警告リストを返す。
     */
    private List<ReceiptResponse.WarningResponse> checkDuplicateWarnings(Long memberPaymentId) {
        if (memberPaymentId == null) {
            return Collections.emptyList();
        }
        List<ReceiptEntity> existing = receiptRepository.findActiveByMemberPaymentId(memberPaymentId);
        if (existing.isEmpty()) {
            return Collections.emptyList();
        }
        List<ReceiptResponse.WarningResponse> warnings = new ArrayList<>();
        for (ReceiptEntity e : existing) {
            warnings.add(ReceiptResponse.WarningResponse.builder()
                    .code("DUPLICATE_PAYMENT")
                    .message("この支払いに対して既に領収書が発行されています（" +
                            e.getReceiptNumber() + "、\u00a5" + e.getAmount() +
                            "）。分割領収書でなければ重複の可能性があります")
                    .build());
        }
        return warnings;
    }

    /**
     * 明細行のバリデーションを行う。
     */
    private void validateLineItems(List<CreateReceiptRequest.LineItemRequest> lineItems, BigDecimal totalAmount) {
        if (lineItems.size() > 10) {
            throw new BusinessException(ReceiptErrorCode.LINE_ITEMS_LIMIT_EXCEEDED);
        }
        BigDecimal sum = lineItems.stream()
                .map(CreateReceiptRequest.LineItemRequest::getAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (sum.compareTo(totalAmount) != 0) {
            throw new BusinessException(ReceiptErrorCode.LINE_ITEMS_AMOUNT_MISMATCH);
        }
    }

    /**
     * 領収書レスポンスを構築する。
     */
    private ReceiptResponse buildReceiptResponse(ReceiptEntity receipt,
                                                  List<ReceiptLineItemEntity> lineItems,
                                                  List<ReceiptResponse.WarningResponse> warnings) {
        List<ReceiptResponse.LineItemResponse> lineItemResponses = lineItems.stream()
                .map(li -> ReceiptResponse.LineItemResponse.builder()
                        .id(li.getId())
                        .description(li.getDescription())
                        .amount(li.getAmount())
                        .taxRate(li.getTaxRate())
                        .taxAmount(li.getTaxAmount())
                        .amountExclTax(li.getAmountExclTax())
                        .build())
                .toList();

        // F08.12 §3.1 是正: pdf_storage_key の NULL 判定からの導出をやめ、pdf_status 列を読む。
        // 旧実装は updatePdfStorageKey() の呼び出し元が 0 件であるため常に GENERATING を返し、
        // 「失敗したのか、まだ生成中なのか」を区別できなかった。
        String pdfStatus = receipt.getPdfStatus() == null
                ? ReceiptPdfStatus.GENERATING.name()
                : receipt.getPdfStatus().name();

        return ReceiptResponse.builder()
                .id(receipt.getId())
                .receiptNumber(receipt.getReceiptNumber())
                .status(receipt.getStatus().name())
                .recipientName(receipt.getRecipientName())
                .recipientPostalCode(receipt.getRecipientPostalCode())
                .recipientAddress(receipt.getRecipientAddress())
                .issuerName(receipt.getIssuerName())
                .issuerPostalCode(receipt.getIssuerPostalCode())
                .issuerAddress(receipt.getIssuerAddress())
                .issuerPhone(receipt.getIssuerPhone())
                .isQualifiedInvoice(receipt.getIsQualifiedInvoice())
                .invoiceRegistrationNumber(receipt.getInvoiceRegistrationNumber())
                .description(receipt.getDescription())
                .amount(receipt.getAmount())
                .taxRate(receipt.getTaxRate())
                .taxAmount(receipt.getTaxAmount())
                .amountExclTax(receipt.getAmountExclTax())
                .lineItems(lineItemResponses)
                .paymentMethodLabel(receipt.getPaymentMethodLabel())
                .paymentDate(receipt.getPaymentDate())
                .issuedAt(receipt.getIssuedAt())
                .issuedBy(ReceiptResponse.IssuedByResponse.builder()
                        .id(receipt.getIssuedBy())
                        .build())
                .sealStamped(receipt.getSealStampLogId() != null)
                .sealStampLogId(receipt.getSealStampLogId())
                .pdfStatus(pdfStatus)
                .pdfDownloadUrl("/api/v1/admin/receipts/" + receipt.getId() + "/pdf")
                .memberPaymentId(receipt.getMemberPaymentId())
                .scheduleId(receipt.getScheduleId())
                .isVoided(receipt.isVoided())
                .voidedAt(receipt.getVoidedAt())
                .voidedBy(receipt.getVoidedBy())
                .voidedReason(receipt.getVoidedReason())
                .warnings(warnings)
                .build();
    }
}
