package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChannelMemberRole;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 求人契約の連絡室をchat内で作成し、切替後の初期境界も同じ取引で保証する。 */
@Service
@RequiredArgsConstructor
public class ChatJobContractChannelService {
    private final ChatChannelRepository channels;
    private final ChatChannelMemberRepository members;
    private final ChatMessageRepository messages;

    /** 契約成立時の強制作成・初期システム投稿という既存契約を保つ。 */
    @Transactional
    public Long createRoom(Long contractId, Long requesterId, Long workerId, String title) {
        ChatChannelEntity channel = channels.save(ChatChannelEntity.builder().channelType(ChannelType.DM)
                .name("求人: " + title).createdBy(requesterId).sourceType("JOB_CONTRACT").sourceId(contractId).build());
        Long boundary = members.isUnreadCutoverActive() ? 0L : null;
        members.save(ChatChannelMemberEntity.builder().channelId(channel.getId()).userId(requesterId)
                .role(ChannelMemberRole.OWNER).lastReadSequence(boundary).build());
        members.save(ChatChannelMemberEntity.builder().channelId(channel.getId()).userId(workerId)
                .role(ChannelMemberRole.MEMBER).lastReadSequence(boundary).build());
        messages.save(ChatMessageEntity.builder().channelId(channel.getId()).senderId(null)
                .body("契約が成立しました。業務に関するやり取りはこちらのチャンネルでどうぞ。")
                .isSystem(true).build());
        return channel.getId();
    }
}
