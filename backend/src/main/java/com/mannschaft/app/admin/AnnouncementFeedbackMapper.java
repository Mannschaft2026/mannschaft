package com.mannschaft.app.admin;

import com.mannschaft.app.admin.dto.ActionTemplateResponse;
import com.mannschaft.app.admin.dto.AnnouncementResponse;
import com.mannschaft.app.admin.entity.AdminActionTemplateEntity;
import com.mannschaft.app.admin.entity.PlatformAnnouncementEntity;
import org.mapstruct.Mapper;

import java.util.List;

/**
 * お知らせ・テンプレートの Entity → DTO 変換マッパー。
 * 目安箱は匿名の投稿者を隠す必要があるため、変換を {@code FeedbackService#toResponse} の 1 か所に限る。
 */
@Mapper(componentModel = "spring")
public interface AnnouncementFeedbackMapper {

    AnnouncementResponse toAnnouncementResponse(PlatformAnnouncementEntity entity);

    List<AnnouncementResponse> toAnnouncementResponseList(List<PlatformAnnouncementEntity> entities);

    ActionTemplateResponse toActionTemplateResponse(AdminActionTemplateEntity entity);

    List<ActionTemplateResponse> toActionTemplateResponseList(List<AdminActionTemplateEntity> entities);
}
