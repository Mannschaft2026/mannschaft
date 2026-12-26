/**
 * 保存直前の照合で見つかった前提の食い違いの分類（陣 A4-7 T8a。CMP-261217-2355）。「照合して送らない（`outdated`）」
 * 経路はすべてこれで判定し、画面は結果の `kind` だけで扱いを分ける。
 *
 * - `none`: 食い違いなし。送ってよい。
 * - `target`: 書き換える対象そのもの（割当・ロール、編集中のグループ）が変わった。入力を捨てて基準を取り直す。
 * - `groups`: 対象は同じで、同意の根拠にしたグループの定義が変わった（`changed`）か、グループが消えた・見えなくなった
 *   （`gone`）。入力を持ち越し、変わった分だけを選び直し、消えた分だけを外す。
 * - `unknown`: 対象の今の値が読めず判別できない。入力を持ち越し、読めた時点で全体を見直してもらう。
 */
import { permissionGroupFingerprint, sameGroupContent } from '~/utils/permissionGroupFingerprint'

export type Staleness =
  | { readonly kind: 'none' | 'target' | 'unknown' }
  | { readonly kind: 'groups', readonly changed: number[], readonly gone: number[] }

/** 割当の置き換えの対象（ロールと割当の中身）。割当が分からなければ `?`。 */
export function assignmentKey(roleName: string, ids: readonly number[] | null | undefined): string {
  return `${roleName}:${ids ? [...ids].sort((a, b) => a - b).join(',') : '?'}`
}

/** `assignmentKey` から、消えたグループを除く（グループの削除に伴う割当の減少は、割当の変更とは数えない）。 */
export function withoutGroups(key: string, gone: ReadonlySet<number>): string {
  const at = key.lastIndexOf(':')
  const ids = key.slice(at + 1)
  if (ids === '?') return key
  return assignmentKey(key.slice(0, at), ids.split(',').filter(Boolean).map(Number).filter(id => !gone.has(id)))
}

export function classifyStaleness(input: {
  /** 書き換える対象の、見た値と今の値（今の値が読めなければ null）。`gone` は消えたグループ。 */
  target: (gone: ReadonlySet<number>) => { seen: string | null, latest: string | null }
  /** 対象の値が同じかの判定（対象がグループそのものなら `sameGroupContent`）。 */
  sameTarget?: (seen: string, latest: string) => boolean
  /** 同意の根拠にしたグループ（ID と、見た内容の指紋）。 */
  seenGroups?: ReadonlyArray<readonly [number, string | undefined]>
  latestGroups?: ReadonlyArray<{ id: number }>
}): Staleness {
  const latest = new Map((input.latestGroups ?? []).map(group => [group.id, group]))
  const gone: number[] = []
  const changed: number[] = []
  /** 今の内容が読めず、変わったかを判定できないグループがある。 */
  let unreadable = false
  for (const [id, seen] of input.seenGroups ?? []) {
    const now = latest.get(id)
    if (!now) {
      gone.push(id)
      continue
    }
    const kind = seen === undefined ? 'target' : classifyGroupStaleness(seen, now)
    if (kind === 'target') changed.push(id)
    else if (kind === 'unknown') unreadable = true
  }
  const target = input.target(new Set(gone))
  if (target.latest === null) return { kind: 'unknown' }
  const same = target.seen === target.latest
    || (target.seen !== null && !!input.sameTarget?.(target.seen, target.latest))
  if (!same) return { kind: 'target' }
  if (unreadable) return { kind: 'unknown' }
  return gone.length || changed.length ? { kind: 'groups', changed, gone } : { kind: 'none' }
}

/** 同意の対象がグループそのものの照合（編集・管理画面の割当・複製・削除）。`latest` は今の一覧の行（無ければ消えた）。 */
export function classifyGroupStaleness(seen: string, latest: object | undefined): 'none' | 'target' | 'unknown' {
  if (!latest) return 'target'
  if (sameGroupContent(seen, permissionGroupFingerprint(latest))) return 'none'
  // 違いがあっても、権限・対象ロールが読めない応答では「変わった」と言えない。
  const { permissions, targetRole } = latest as { permissions?: unknown, targetRole?: unknown }
  return Array.isArray(permissions) && typeof targetRole === 'string' ? 'target' : 'unknown'
}

export type StaleKind = Exclude<Staleness['kind'], 'none'>

/**
 * 照合の分類と案内文の対応（この 1 か所だけ）。確かめられていない（`unknown`）ことを「変わった」と言わない。
 * `assignment`: メンバーの割当の置き換え／`group`: 権限グループそのもの。
 */
export const STALE_MESSAGE_KEYS: Readonly<Record<'assignment' | 'group', Readonly<Record<StaleKind, string>>>> = {
  assignment: {
    target: 'teamAffiliations.member_menu.assigned_changed',
    groups: 'teamAffiliations.member_menu.groups_changed_reload',
    unknown: 'teamAffiliations.member_menu.current_unknown',
  },
  group: {
    target: 'teamAffiliations.group_form.changed_elsewhere',
    groups: 'teamAffiliations.group_form.changed_elsewhere',
    unknown: 'teamAffiliations.group_form.unverified_reload',
  },
}
