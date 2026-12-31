package com.mannschaft.app.user.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.social.service.FollowService;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.MediaUrlResolver;
import com.mannschaft.app.contact.repository.ContactRequestBlockRepository;
import com.mannschaft.app.contact.repository.ContactRequestRepository;
import com.mannschaft.app.contact.service.ContactService;
import com.mannschaft.app.user.UserErrorCode;
import com.mannschaft.app.user.dto.UserBlockResponse;
import com.mannschaft.app.user.entity.UserBlockEntity;
import com.mannschaft.app.user.repository.UserBlockRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * ユーザーブロック機能のサービス。
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class UserBlockService {

    private final UserBlockRepository userBlockRepository;
    private final UserRepository userRepository;
    private final ContactRequestRepository contactRequestRepository;
    private final ContactRequestBlockRepository contactRequestBlockRepository;
    private final ContactService contactService;
    private final ChatChannelRepository chatChannelRepository;
    private final MediaUrlResolver mediaUrlResolver;
    private final UserRowLockService userRowLockService;
    private final FollowService followService;

    /**
     * 指定ユーザーをブロックする。
     * 自分自身のブロック・重複ブロックはエラー。
     *
     * <p>CMP-261008-1704（軍議案 §2.3・殿の補正 中2）: 両端の users 行を {@link UserRowLockService#lockAll} で ID 昇順に
     * ロックしてから判定する（フォロー・退会申請・取消・物理削除と同じ users 行のロックで直列化する）。相手が有効でない
     * （不在・退会申請中・FROZEN・ARCHIVED など）なら 404 で何も書かない。成立したら同じ取引で両方向の USER→USER
     * フォローを social の公開 Service で削除する。どこかで失敗したら取引全体をロールバックする（ブロックだけが残って
     * フォローと併存する、またはフォローだけが消える中間状態を作らない）。</p>
     *
     * <p>越境の理由（{@code domain_db_design_principles.md} 原則 5 の例外。監査済み例外として D-3T に登録）:
     * 「ブロック関係とフォロー関係が併存しない」不変条件をコミットの時点で成立させるため、ブロックの保存とフォローの
     * 削除を 1 取引で行う。auth（users 行のロック）・social（フォローの削除）へは各ドメインの公開 Service 経由でだけ触れる。</p>
     *
     * @param blockerId ブロックするユーザーID
     * @param targetId  ブロックされるユーザーID
     */
    @Transactional
    // TODO: userドメインがcontactドメイン(ContactService/ContactRequestRepository/ContactRequestBlockRepository)・chatドメイン(ChatChannelRepository)・authドメイン(UserRepository)をまたいでいる。将来はUserBlockedEventで分離予定
    public void block(Long blockerId, Long targetId) {
        // 自分自身チェック
        if (blockerId.equals(targetId)) {
            throw new BusinessException(UserErrorCode.USER_003);
        }
        Map<Long, UserRowLockService.UserState> states = userRowLockService.lockAll(blockerId, targetId);
        if (states.get(blockerId) != UserRowLockService.UserState.ACTIVE) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        if (states.get(targetId) != UserRowLockService.UserState.ACTIVE) {
            throw new BusinessException(UserErrorCode.USER_004);
        }
        // 重複チェック
        if (userBlockRepository.existsByBlockerIdAndBlockedId(blockerId, targetId)) {
            throw new BusinessException(UserErrorCode.USER_001);
        }
        UserBlockEntity entity = UserBlockEntity.builder()
                .blockerId(blockerId)
                .blockedId(targetId)
                .build();
        userBlockRepository.save(entity);

        // ブロックとフォローを併存させない（F04.1・CMP-261008-1704 Q3）。ブロックを解除してもフォローは戻らない
        followService.removeUserFollowsBetween(blockerId, targetId);

        // F04.8 ブロック副作用処理
        // 1. 双方の連絡先フォルダから相手を削除
        contactService.removeContactFromFolder(blockerId, targetId);
        contactService.removeContactFromFolder(targetId, blockerId);
        // 承認済みの関係も消す（残すと解除後に再申請なしで連絡先へ戻せてしまう。CMP-261231-2005）
        contactService.removeAcceptedRelations(blockerId, targetId);

        // 2. PENDING 申請をキャンセル
        contactRequestRepository.findByRequesterIdAndTargetIdAndStatus(blockerId, targetId, "PENDING")
                .ifPresent(r -> r.cancel());
        contactRequestRepository.findByRequesterIdAndTargetIdAndStatus(targetId, blockerId, "PENDING")
                .ifPresent(r -> r.cancel());

        // 3. 申請事前拒否リストに追加（ブロック解除まで申請も受けない）
        if (!contactRequestBlockRepository.existsByUserIdAndBlockedId(blockerId, targetId)) {
            contactRequestBlockRepository.save(
                    com.mannschaft.app.contact.entity.ContactRequestBlockEntity.builder()
                            .userId(blockerId).blockedId(targetId).build());
        }

        // 4. DM チャンネルをアーカイブ
        chatChannelRepository.findDmChannelBetween(blockerId, targetId)
                .ifPresent(ChatChannelEntity::archive);
    }

    /**
     * 指定ユーザーのブロックを解除する。
     * ブロック関係が存在しない場合はエラー。
     *
     * @param blockerId ブロックを解除するユーザーID
     * @param targetId  ブロック解除されるユーザーID
     */
    @Transactional
    // TODO: userドメインとcontactドメイン(ContactRequestBlockRepository)をまたいでいる。将来はUserUnblockedEventで分離予定
    public void unblock(Long blockerId, Long targetId) {
        // 存在チェック
        if (!userBlockRepository.existsByBlockerIdAndBlockedId(blockerId, targetId)) {
            throw new BusinessException(UserErrorCode.USER_002);
        }
        userBlockRepository.deleteByBlockerIdAndBlockedId(blockerId, targetId);

        // F04.8 ブロック解除副作用: contact_request_blocks も解除
        if (contactRequestBlockRepository.existsByUserIdAndBlockedId(blockerId, targetId)) {
            contactRequestBlockRepository.deleteByUserIdAndBlockedId(blockerId, targetId);
        }
        // 連絡先関係・DMチャンネルは復元しない（再申請が必要）
    }

    /**
     * ブロック一覧を取得する。ブロック対象ユーザーの表示名・アバターURLを付与して返却する。
     *
     * @param blockerId ブロックしているユーザーID
     * @return ブロック一覧
     */
    public List<UserBlockResponse> listBlocks(Long blockerId) {
        List<UserBlockEntity> blocks = userBlockRepository.findByBlockerId(blockerId);
        if (blocks.isEmpty()) {
            return List.of();
        }

        // ブロック対象ユーザーIDを一括取得してマップ化
        List<Long> blockedIds = blocks.stream()
                .map(UserBlockEntity::getBlockedId)
                .toList();
        Map<Long, UserEntity> userMap = userRepository.findAllById(blockedIds).stream()
                .collect(Collectors.toMap(UserEntity::getId, u -> u));

        return blocks.stream()
                .map(block -> {
                    UserEntity user = userMap.get(block.getBlockedId());
                    return UserBlockResponse.builder()
                            .blockedId(block.getBlockedId())
                            .blockedFullName(user != null ? user.getLastName() + " " + user.getFirstName() : null)
                            .blockedAvatarUrl(user != null ? mediaUrlResolver.resolve(user.getAvatarUrl()) : null)
                            .createdAt(block.getCreatedAt())
                            .build();
                })
                .toList();
    }

    /**
     * ブロック関係が存在するか確認する（他サービスから参照用）。
     *
     * @param blockerId ブロックしているユーザーID
     * @param blockedId ブロックされているユーザーID
     * @return ブロックされている場合 true
     */
    public boolean isBlocked(Long blockerId, Long blockedId) {
        return userBlockRepository.existsByBlockerIdAndBlockedId(blockerId, blockedId);
    }
}
