package com.mannschaft.app.knowledgebase.dto;

/** 他ドメインへ渡すページの参照（閲覧できると判定したものだけ）。 */
public record KbPageReference(Long id, String title, String scopeType, Long scopeId, boolean canEdit) {}
