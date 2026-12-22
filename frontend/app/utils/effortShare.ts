import type {
  EffortOwnerShareState,
  EffortShareMappingBody,
} from '~/composables/useEffortShareApi'
import type { EffortSnapshotField } from '~/utils/effortFields'
import { getApiErrorCode, getLoadErrorHttpStatus } from '~/utils/loadError'

/** 加入期間の終了（自己脱退・管理者による所属解除）で失効した共有の理由コード（BE の EffortShareTxService.MEMBERSHIP_ENDED）。 */
export const EFFORT_SHARE_MEMBERSHIP_ENDED = 'EFFORT_SHARE_MEMBERSHIP_ENDED'

/** 60 秒を超えて PENDING のままなら明示再試行できる（API 契約 §4.1）。 */
export const EFFORT_PENDING_RETRY_AFTER_MS = 60_000

/**
 * 努力由来のタイムライン投稿か。BE が対応表（timeline_effort_sources）の有無だけで付ける `sourceType` で判定する
 * （API 契約 §4.2）。本文は見ない（通常の投稿に同じ文字列を書いても努力カードにならない＝偽装できない）。
 */
export function isEffortTimelinePost(post: { sourceType?: string | null } | null | undefined): boolean {
  return post?.sourceType === 'PERSONAL_EFFORT_SHARE'
}

export interface EffortShareLike {
  state?: EffortOwnerShareState
  updatedAt?: string
  lastErrorCode?: string
}

/** 共有状態の表示キー（親設計 §2.1・§4.2）。脱退による取消は補足キーを併記する。 */
export function effortShareStatus(share: EffortShareLike | null | undefined): { key: string; noteKey: string | null } | null {
  if (!share?.state) return null
  switch (share.state) {
    case 'PENDING': return { key: 'effort.status.pending', noteKey: null }
    case 'VISIBLE': return { key: 'effort.status.visible', noteKey: null }
    case 'FAILED': return { key: 'effort.status.failed', noteKey: null }
    case 'MODERATED': return { key: 'effort.status.moderated', noteKey: null }
    case 'REVOKED':
      return {
        key: 'effort.status.revoked',
        noteKey: share.lastErrorCode === EFFORT_SHARE_MEMBERSHIP_ENDED ? 'effort.status.revokedMembership' : null,
      }
    default: return null
  }
}

export function canRetryEffortShare(share: EffortShareLike | null | undefined, now: number = Date.now()): boolean {
  if (!share) return false
  if (share.state === 'FAILED') return true
  if (share.state !== 'PENDING') return false
  const updated = share.updatedAt ? Date.parse(share.updatedAt) : Number.NaN
  return Number.isFinite(updated) && now - updated > EFFORT_PENDING_RETRY_AFTER_MS
}

export function canRevokeEffortShare(share: EffortShareLike | null | undefined): boolean {
  return share?.state === 'PENDING' || share?.state === 'VISIBLE' || share?.state === 'FAILED'
}

/** 同じ semantic・unit・type の原本項目だけが、共有項目へ値を引き継げる候補（API 契約 §4）。 */
export function compatibleSourceFields(
  target: EffortSnapshotField,
  sources: readonly EffortSnapshotField[],
): EffortSnapshotField[] {
  return sources.filter((s) => s.semantic === target.semantic && s.unit === target.unit && s.type === target.type)
}

export interface EffortMappingRow {
  targetFieldKey: string
  /** null = 引き継がない */
  sourceFieldKey: string | null
  valueOverride: string
}

/** 共有項目ごとの初期対応。候補が1つに決まる項目だけ自動で引き継ぐ。 */
export function buildDefaultMappingRows(
  targets: readonly EffortSnapshotField[],
  sources: readonly EffortSnapshotField[],
): EffortMappingRow[] {
  return targets.map((tg) => {
    const cands = compatibleSourceFields(tg, sources)
    return {
      targetFieldKey: tg.fieldKey ?? '',
      sourceFieldKey: cands.length === 1 ? (cands[0]!.fieldKey ?? null) : null,
      valueOverride: '',
    }
  })
}

/** 送信用 mappings。sourceFieldKey と valueOverride は同時に送らない（BE が拒否する）。 */
export function toMappingBody(rows: readonly EffortMappingRow[]): EffortShareMappingBody[] {
  return rows.map((r) => {
    if (r.sourceFieldKey) return { targetFieldKey: r.targetFieldKey, sourceFieldKey: r.sourceFieldKey, valueOverride: null }
    const v = r.valueOverride.trim()
    return { targetFieldKey: r.targetFieldKey, sourceFieldKey: null, valueOverride: v === '' ? null : v }
  })
}

/** 共有エラーを利用者向けの i18n キーへ。分類できないものは null（呼び出し側が共通のエラー処理へ回す）。 */
export function effortShareErrorKey(e: unknown): string | null {
  const code = getApiErrorCode(e)
  switch (code) {
    case 'EFFORT_002': return 'effort.error.templateRetired'
    case 'EFFORT_003': return 'effort.error.interactionDisabled'
    case 'EFFORT_004': return 'effort.error.teamUnavailable'
    case 'EFFORT_005': return 'effort.error.shareFailed'
    default: break
  }
  if (getLoadErrorHttpStatus(e) === 409) return 'effort.error.shareUnavailable'
  return null
}

interface OwnerVersioned {
  version?: number
  share?: { version?: number } | null
}

/**
 * 応答の原本が、手元で既に知っている原本より古いか（保存前に始まった状態確認 GET が保存後に届いた等）。
 * 原本の version が小さい、または同じ version で共有の version が小さいなら古い。古い応答は一覧・フォーム・
 * ポーリングの終了判定のどれにも使わない（保存結果を巻き戻さない）。
 */
export function isStaleOwnerRecord(incoming: OwnerVersioned, current: OwnerVersioned | null | undefined): boolean {
  if (!current) return false
  const iv = incoming.version ?? 0
  const cv = current.version ?? 0
  if (iv !== cv) return iv < cv
  return (incoming.share?.version ?? -1) < (current.share?.version ?? -1)
}
