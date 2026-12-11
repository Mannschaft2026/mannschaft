package com.mannschaft.app.member.dto;

import jakarta.validation.constraints.NotNull;

/** チーム紹介ページの本人編集許可だけを変更する。 */
public record UpdatePageSelfEditRequest(@NotNull Boolean allowSelfEdit) {
}
