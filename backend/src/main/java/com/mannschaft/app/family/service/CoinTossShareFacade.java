package com.mannschaft.app.family.service;

import com.mannschaft.app.chat.dto.SendMessageRequest;
import com.mannschaft.app.chat.service.ChatMessageFacade;
import com.mannschaft.app.chat.service.ChatShareTargetQueryService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.family.FamilyErrorCode;
import com.mannschaft.app.family.dto.CoinTossResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * コイントス結果をチームのチャットへ共有する段取り役（CMP-261224-0933）。
 *
 * <p>「共有済みの印（family）」と「メッセージの投稿（chat）」は別ドメインの書き込みなので、1つの TX にまとめない。
 * <b>本クラスに {@code @Transactional} を付けてはならない</b>（CLAUDE.md DB 設計の原則5・番人 D-3T）。</p>
 * <ol>
 *   <li>共有してよい人・結果かを確かめる（{@link CoinTossService#getShareable}）</li>
 *   <li>共有先のチャンネルを確かめる。使えない理由は区別せず FAMILY_034（存在を漏らさない）</li>
 *   <li>印を条件付き UPDATE で付ける。同時の要求は1つだけが通るので、投稿は1件になる</li>
 *   <li>実行者本人の発言としてチャットへ投稿する</li>
 *   <li>投稿に失敗したら印を戻し、元の例外をそのまま投げる</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CoinTossShareFacade {

    private final CoinTossService coinTossService;
    private final CoinTossShareWriter coinTossShareWriter;
    private final ChatShareTargetQueryService chatShareTargetQueryService;
    private final ChatMessageFacade chatMessageFacade;
    private final NameResolverService nameResolverService;

    /**
     * コイントスの結果を、実行者本人の発言としてチームのチャンネルへ投稿する。
     *
     * @param teamId    チーム ID
     * @param id        コイントス結果 ID
     * @param userId    操作ユーザー ID
     * @param channelId 共有先のチャンネル ID
     * @return 共有済みになった結果
     */
    public ApiResponse<CoinTossResponse> share(Long teamId, Long id, Long userId, Long channelId) {
        CoinTossResponse toss = coinTossService.getShareable(teamId, id, userId);
        if (!chatShareTargetQueryService.canShareToTeamChannel(teamId, channelId, userId)) {
            throw new BusinessException(FamilyErrorCode.FAMILY_034);
        }
        // 印を付けた後に失敗しうる処理を投稿だけにするため、文面は先に作る
        String message = formatMessage(nameResolverService.resolveUserDisplayName(userId), toss);

        if (!coinTossShareWriter.claim(id)) {
            throw new BusinessException(FamilyErrorCode.FAMILY_009);
        }
        try {
            chatMessageFacade.sendMessage(channelId, new SendMessageRequest(message, null, null, null), userId);
        } catch (RuntimeException | Error sendFailure) {
            releaseAfter(sendFailure, id);
            throw sendFailure;
        }
        log.info("コイントス結果をチャットに共有: coinTossId={}, teamId={}, channelId={}, userId={}",
                id, teamId, channelId, userId);
        return ApiResponse.of(new CoinTossResponse(toss.getId(), toss.getMode(), toss.getQuestion(), toss.getOptions(),
                toss.getResultIndex(), toss.getResult(), true, toss.getCreatedAt()));
    }

    private void releaseAfter(Throwable sendFailure, Long id) {
        try {
            coinTossShareWriter.release(id);
        } catch (RuntimeException releaseFailure) {
            // 印が残ると再共有できないため、どの行かを残す。呼び出し元へは元の失敗を伝える
            log.error("共有に失敗したコイントスの印を戻せませんでした: coinTossId={}", id, releaseFailure);
            sendFailure.addSuppressed(releaseFailure);
        }
    }

    /** チャットは平文で表示されるため、Markdown の強調は付けない。 */
    private static String formatMessage(String displayName, CoinTossResponse toss) {
        String question = toss.getQuestion();
        String questionPart = question == null || question.isBlank() ? "" : "Q: " + question + " ";
        return "🪙 " + displayName + " がコイントス！ " + questionPart + "→ " + toss.getResult() + " 🎉";
    }
}
