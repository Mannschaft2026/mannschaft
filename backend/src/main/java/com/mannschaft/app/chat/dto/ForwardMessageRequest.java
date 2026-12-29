package com.mannschaft.app.chat.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.mannschaft.app.chat.service.ChatChannelMutationScope;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;

/** メッセージ転送リクエストDTO。 */
@Getter
public class ForwardMessageRequest {

    @NotNull
    private final Long targetChannelId;

    private final String additionalComment;

    @Getter(onMethod_ = {@JsonIgnore, @Schema(hidden = true)})
    @JsonIgnore
    @Schema(hidden = true)
    private final AuthorizedChannels authorizedChannels;

    @JsonCreator
    public ForwardMessageRequest(Long targetChannelId, String additionalComment) {
        this(targetChannelId, additionalComment, null);
    }

    private ForwardMessageRequest(Long targetChannelId, String additionalComment, AuthorizedChannels authorizedChannels) {
        this.targetChannelId = targetChannelId;
        this.additionalComment = additionalComment;
        this.authorizedChannels = authorizedChannels;
    }

    @JsonIgnore
    @Schema(hidden = true)
    public ForwardMessageRequest authorizedFor(ChatChannelMutationScope.Snapshot source,
                                               ChatChannelMutationScope.Snapshot target) {
        return new ForwardMessageRequest(targetChannelId, additionalComment, new AuthorizedChannels(source, target));
    }

    public record AuthorizedChannels(ChatChannelMutationScope.Snapshot source, ChatChannelMutationScope.Snapshot target) {
    }
}
