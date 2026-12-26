package com.mannschaft.app.reservation.service;

import com.mannschaft.app.reservation.event.ReservationTemplateStaffUnassignableEvent;
import com.mannschaft.app.reservation.repository.ReservationSlotTemplateRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;

/**
 * 予約枠テンプレの担当者の警告の確保と解除（CMP-261216-1048 PR-3。F03.4.2「担当者の警告」）。
 *
 * <p>枠の生成の入口（{@link ReservationGenerationStaffGuard}）が担当者を判定した結果を受け取り、通知済みの列
 * {@code reservation_slot_templates.staff_warning_notified_at} を、生成のチャンクより前の<b>別のトランザクション</b>
 * （REQUIRES_NEW）で確保・解除する。生成が 0 件でも失敗しても確保は残り、次の実行で重ねて通知しない。</p>
 *
 * <ul>
 *   <li>文の数はテンプレの数に依らず一定: 行ロックの SELECT 1 本、確保の UPDATE 1 本、解除の UPDATE 1 本（最大 3 本）。</li>
 *   <li>確保: 担当者になれないと判定したテンプレのうち、行の担当者が判定した担当者と同じで、列が NULL のもの。
 *       宛先が 0 人なら確保しない（後で宛先ができれば次の検知で通知する）。</li>
 *   <li>解除: 担当者になれると判定したテンプレのうち、行の担当者が判定した担当者と同じで、列が立っているもの。
 *       古い担当者についての判定で、新しい担当者についての確保を消さない。</li>
 *   <li>確保できたテンプレが 1 件以上あれば、同じトランザクションで {@link ReservationTemplateStaffUnassignableEvent} を発行する。
 *       通知はコミット後の非同期処理で送る（最大 1 回。送信の失敗は再送しない）。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReservationTemplateStaffWarningService {

    private final ReservationSlotTemplateRepository templateRepository;
    private final ApplicationEventPublisher eventPublisher;

    /**
     * 担当者の判定の結果から、通知済みの列を確保・解除し、確保できたら通知のイベントを発行する。
     *
     * @param teamId       チーム ID
     * @param unassignable 担当者になれないと判定したテンプレ → そのとき判定した担当者
     * @param assignable   担当者になれると判定し、読み込んだ時点で列が立っていたテンプレ → そのとき判定した担当者
     * @param recipientIds 通知の宛先（解決済み。空なら確保しない）
     * @return 確保・解除した件数
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ClaimResult claimAndPublish(Long teamId, Map<UUID, Long> unassignable, Map<UUID, Long> assignable,
                                       List<Long> recipientIds) {
        TreeSet<UUID> ids = new TreeSet<>(ReservationTemplateStaffWarningService::compareBinary);
        ids.addAll(unassignable.keySet());
        ids.addAll(assignable.keySet());
        if (ids.isEmpty()) {
            return new ClaimResult(0, 0);
        }
        boolean canClaim = recipientIds != null && !recipientIds.isEmpty();
        List<UUID> claimIds = new ArrayList<>();
        List<UUID> resetIds = new ArrayList<>();
        for (Object[] row : templateRepository.lockForStaffWarning(teamId, toBinary(ids))) {
            UUID id = fromBinary((byte[]) row[0]);
            Long staff = row[1] == null ? null : ((Number) row[1]).longValue();
            boolean notified = row[2] != null;
            if (canClaim && !notified && unassignable.containsKey(id)
                    && Objects.equals(staff, unassignable.get(id))) {
                claimIds.add(id);
            }
            if (notified && assignable.containsKey(id) && Objects.equals(staff, assignable.get(id))) {
                resetIds.add(id);
            }
        }
        int claimed = claimIds.isEmpty() ? 0 : templateRepository.claimStaffWarning(teamId, toBinary(claimIds));
        int reset = resetIds.isEmpty() ? 0 : templateRepository.resetStaffWarning(teamId, toBinary(resetIds));
        if (claimed > 0) {
            eventPublisher.publishEvent(new ReservationTemplateStaffUnassignableEvent(teamId, recipientIds, claimIds));
        }
        if (claimed > 0 || reset > 0) {
            log.info("予約枠テンプレの担当者の警告: teamId={}, claimed={}, reset={}, recipients={}",
                    teamId, claimed, reset, canClaim ? recipientIds.size() : 0);
        }
        return new ClaimResult(claimed, reset);
    }

    /**
     * テンプレの更新で担当者を変えた・外したとき、同じトランザクションで通知済みの列を NULL へ戻す。
     * 後続の検証で更新が失敗すれば、担当者と一緒にロールバックされる。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void resetOnStaffChange(Long teamId, UUID templateId) {
        templateRepository.resetStaffWarning(teamId, List.of(toBinary(templateId)));
    }

    /**
     * 確保・解除の件数。
     *
     * @param claimedCount 確保したテンプレの数（通知の本文の件数）
     * @param resetCount   解除したテンプレの数
     */
    public record ClaimResult(int claimedCount, int resetCount) { }

    private static List<byte[]> toBinary(java.util.Collection<UUID> ids) {
        List<byte[]> result = new ArrayList<>(ids.size());
        for (UUID id : ids) {
            result.add(toBinary(id));
        }
        return result;
    }

    /** UUID を BINARY(16)（{@code UuidV7Entity} と同じ MSB→LSB）へ。 */
    private static byte[] toBinary(UUID uuid) {
        ByteBuffer buffer = ByteBuffer.allocate(16);
        buffer.putLong(uuid.getMostSignificantBits());
        buffer.putLong(uuid.getLeastSignificantBits());
        return buffer.array();
    }

    private static UUID fromBinary(byte[] bytes) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        return new UUID(buffer.getLong(), buffer.getLong());
    }

    /** BINARY(16) の並び（符号なしのバイト順）で比べる。行ロックを取る順を DB の ID 順に揃えるため。 */
    private static int compareBinary(UUID a, UUID b) {
        int high = Long.compareUnsigned(a.getMostSignificantBits(), b.getMostSignificantBits());
        return high != 0 ? high : Long.compareUnsigned(a.getLeastSignificantBits(), b.getLeastSignificantBits());
    }
}
