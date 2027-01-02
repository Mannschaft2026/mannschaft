package com.mannschaft.app.inbox.service;

/**
 * 受信箱の 2 段目で読む、表示するカードの中身（CMP-270101-0901）。
 *
 * @param title     タイトル
 * @param excerpt   抜粋（null 可）
 * @param actionUrl 行き先 URL（null 可）
 */
public record InboxItemContent(String title, String excerpt, String actionUrl) {
}
