import type { AnnouncementFeedDto, AnnouncementFeedItem } from '~/types/announcement'
import type { BroadcastTargetAudience } from '~/types/announcement_broadcast'
import dayjs from 'dayjs'
import timezone from 'dayjs/plugin/timezone'
import utc from 'dayjs/plugin/utc'
import { parseWallClockInTz } from '~/utils/wallClock'

dayjs.extend(utc)
dayjs.extend(timezone)

/** BE（TimeZoneConfig / UserZoneLocalDateTimeParser.SERVER_ZONE）の壁時計ゾーン。一覧 API の LocalDateTime はこの壁時計。 */
const SERVER_ZONE = 'Asia/Tokyo'
const HAS_OFFSET = /(Z|[+-]\d{2}:?\d{2})$/i
const WALL_CLOCK = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d+)?)?$/

/**
 * オフセット無しの日時（BE の JST 壁時計）を +09:00 付きへ正規化する。
 * ブラウザのローカル TZ で解釈されて相対時刻がずれるのを防ぐ。オフセット付き・解釈不能な値は変えない。
 * 恒久策は BE の DTO を OffsetDateTime 化すること。
 */
function normalizeWallClock(value: string): string
function normalizeWallClock(value: string | null | undefined): string | null | undefined
function normalizeWallClock(value: string | null | undefined): string | null | undefined {
  if (!value || HAS_OFFSET.test(value) || !WALL_CLOCK.test(value)) return value
  const parsed = parseWallClockInTz(value, SERVER_ZONE)
  return parsed.isValid() ? parsed.format() : value
}

/** generated DTO から表示名だけを変換する。古い実在 sourceUrl は保持し、URL を捏造しない。 */
type FeedInput = Partial<AnnouncementFeedDto> & Partial<Pick<AnnouncementFeedItem,
  'title' | 'excerpt' | 'sourceUrl' | 'author' | 'sourceMeta' | 'pinnedAt' | 'contentPreviewAvailable'
  | 'targetAudience' | 'isAdvertisement' | 'advertiserAccountId' | 'messagingCampaignId' | 'channelType' | 'mine'>>

export function toAnnouncementItem(input: FeedInput): AnnouncementFeedItem {
  if (!input.id || !input.scopeId || !['TEAM', 'ORGANIZATION'].includes(input.scopeType ?? '')) {
    throw new Error('Announcement feed has no valid owning scope')
  }
  const locked = input.accessState === 'LOCKED'
  const sourceType = locked ? null : input.sourceType ?? null
  return {
    id: input.id,
    scopeType: input.scopeType as AnnouncementFeedItem['scopeType'],
    scopeId: input.scopeId,
    sourceType,
    sourceId: locked ? null : input.sourceId ?? null,
    sourceUrl: locked ? null : input.sourceUrl ?? null,
    title: input.titleCache ?? input.title ?? '',
    excerpt: locked ? null : input.excerptCache ?? input.excerpt ?? null,
    priority: (input.priority ?? 'NORMAL') as AnnouncementFeedItem['priority'],
    isPinned: input.isPinned === true,
    isRead: input.isRead === true,
    pinnedAt: input.pinnedAt ?? null,
    visibility: (input.visibility ?? 'PUBLIC') as AnnouncementFeedItem['visibility'],
    // BE の一覧 API は author を持たず authorId のみ返す。既存の author があれば優先
    author: input.author ?? (input.authorId != null ? { id: input.authorId } : null),
    mine: input.mine,
    sourceMeta: locked ? null : input.sourceMeta ?? null,
    targetAudience: locked ? null : input.targetAudience ?? null,
    startsAt: normalizeWallClock(input.startsAt) ?? null,
    expiresAt: normalizeWallClock(input.expiresAt) ?? null,
    createdAt: normalizeWallClock(input.createdAt) ?? '',
    accessState: locked ? 'LOCKED' : 'FULL',
    contentPreviewAvailable: input.contentPreviewAvailable
      ?? (!locked && (sourceType === 'BLOG_POST' || sourceType === 'BULLETIN_THREAD')),
    isAdvertisement: input.isAdvertisement,
    advertiserAccountId: input.advertiserAccountId,
    messagingCampaignId: input.messagingCampaignId,
    channelType: input.channelType,
  }
}

/** Dashboard の既存 snake_case 集約を同じ adapter へ渡す。各feed所有scopeは必須。 */
export function toDashboardAnnouncementItem(input: Record<string, unknown>): AnnouncementFeedItem {
  const number = (key: string): number | undefined => typeof input[key] === 'number' ? input[key] as number : undefined
  const string = (key: string): string | undefined => typeof input[key] === 'string' ? input[key] as string : undefined
  // 送信時の宛先の記録（AC-H17）。BE は組織 MEMBER 以上にだけ載せる。中身は告知 API と同じ camelCase のオブジェクト
  const audience = input.target_audience
  const targetAudience = audience !== null && typeof audience === 'object' ? audience as BroadcastTargetAudience : undefined
  return toAnnouncementItem({
    id: number('id'), scopeId: number('scope_id'), scopeType: string('scope_type'),
    sourceId: number('source_id'), sourceType: string('source_type'),
    titleCache: string('title_cache'), excerptCache: string('excerpt_cache'),
    sourceUrl: string('source_url'),
    priority: string('priority'), accessState: string('access_state'),
    isPinned: input.is_pinned === true, isRead: input.is_read === true,
    // ダッシュボードは作者 ID を返さず、閲覧者が登録者かの真偽値だけを返す（CMP-261224-0722）
    mine: input.mine === true,
    contentPreviewAvailable: typeof input.content_preview_available === 'boolean' ? input.content_preview_available : undefined,
    createdAt: string('created_at'), expiresAt: string('expires_at'), startsAt: string('starts_at'),
    targetAudience,
  })
}

/** ピン留め優先 → 作成日時の新しい順 → id の大きい順（BE と同じ並び） */
export function sortAnnouncementFeed<T extends { id: number; isPinned: boolean; createdAt: string }>(items: T[]): T[] {
  return [...items].sort((a, b) => {
    if (a.isPinned !== b.isPinned) return a.isPinned ? -1 : 1
    const ta = Date.parse(a.createdAt)
    const tb = Date.parse(b.createdAt)
    if (ta !== tb && !Number.isNaN(ta) && !Number.isNaN(tb)) return tb - ta
    return b.id - a.id
  })
}

/** ダッシュボードのお知らせウィジェットで成功した操作のうち、項目の状態が変わるもの。 */
export interface DashboardNoticeChange {
  id: number
  isPinned?: boolean
  isRead?: boolean
}

/** ウィジェットの操作結果を、親パネルが持つダッシュボード応答（snake_case）へ反映した新しい配列を返す。 */
export function applyDashboardNoticeChange(
  notices: Record<string, unknown>[],
  change: DashboardNoticeChange,
): Record<string, unknown>[] {
  const updated = notices.map(notice => Number(notice.id) !== change.id
    ? notice
    : {
        ...notice,
        ...(change.isPinned !== undefined && { is_pinned: change.isPinned }),
        ...(change.isRead !== undefined && { is_read: change.isRead }),
      })
  if (change.isPinned === undefined) return updated
  // ウィジェットは受け取った順で表示するので、ピン状態を変えたら BE と同じ並びへ直す
  return sortAnnouncementFeed(updated.map(notice => ({
    id: Number(notice.id),
    isPinned: notice.is_pinned === true,
    createdAt: String(notice.created_at ?? ''),
    notice,
  }))).map(entry => entry.notice)
}
