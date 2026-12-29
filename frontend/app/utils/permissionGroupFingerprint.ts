/**
 * 権限グループの「保存内容」の指紋（陣 A4-7 T8a。CMP-261217-2355）。送る直前の照合・取り直し後の見比べは、
 * すべてここで作った指紋を `sameGroupContent` で比べる。
 *
 * 不変条件: 指紋には保存される内容だけを入れる（下の許可リスト）。表示版（開閉状態）から決まる属性は入れない。
 * 開閉の切り替えだけで「内容が変わった」とすると、利用者の入力を捨ててしまう。保存される項目が増えたら、ここに足す。
 * - `restrictedByExtendedScope`・`retainedByExtendedScope` は開閉で決まる。`memberCount`・日時は保存内容ではない。
 * - 範囲外の権限名は、閉鎖中の応答では名前が隠れることがある（T3b＋T11 後）。隠れて中身が分からないときは
 *   「分からない」（null）とし、範囲内だけを比べる。見えているときは `permissions` と保持分を合わせて比べる。
 */
import { OUT_OF_SCOPE_PERMISSION_NAMES } from '~/constants/permissionExtendedScope.generated'

/** 保存内容の項目（権限以外）。id は対象の取り違えを防ぐために含める。 */
const SAVED_FIELDS = ['id', 'name', 'description', 'targetRole'] as const

interface Fingerprint {
  /** 開閉によらず見える内容。 */
  readonly content: ReadonlyArray<readonly [string, unknown]>
  /** 範囲外の権限。応答から隠れていて分からなければ null。 */
  readonly outOfScope: readonly string[] | null
}

const namesOf = (value: unknown): string[] => (Array.isArray(value) ? value.map(String) : [])

export function permissionGroupFingerprint(group: object): string {
  const source = group as Record<string, unknown>
  const permissions = namesOf(source.permissions)
  const isOutOfScope = (name: string) => OUT_OF_SCOPE_PERMISSION_NAMES.includes(name)
  const inScope = permissions.filter(name => !isOutOfScope(name)).sort()
  const outOfScope = [...new Set([...permissions.filter(isOutOfScope), ...namesOf(source.retainedByExtendedScope)])].sort()
  const content: Array<readonly [string, unknown]> = SAVED_FIELDS
    .map(key => [key, source[key] ?? null] as const)
  // 権限が未取得の応答（null）は、空の権限（[]）と区別する。
  content.push(['permissions', Array.isArray(source.permissions) ? inScope : null])
  const hidden = source.restrictedByExtendedScope === true && outOfScope.length === 0
  return JSON.stringify({ content, outOfScope: hidden ? null : outOfScope } satisfies Fingerprint)
}

const parse = (fingerprint: string): Fingerprint | null =>
  fingerprint ? JSON.parse(fingerprint) as Fingerprint : null

const contentValue = (fingerprint: Fingerprint, key: string): unknown =>
  fingerprint.content.find(([name]) => name === key)?.[1]

/**
 * 照合の根拠に使える指紋か（必須属性の権限と対象ロールが読めた）。読めない指紋は、一致して見えても一致とは言えない。
 */
export function isReadableFingerprint(fingerprint: string): boolean {
  const value = parse(fingerprint)
  return value !== null && Array.isArray(contentValue(value, 'permissions'))
    && typeof contentValue(value, 'targetRole') === 'string'
}

/**
 * 権限の集合が完全に分かる行なら、その全部の権限名（範囲外を含む）。範囲外の名前が隠れている（`restrictedByExtendedScope`
 * で名前が無い）か、権限が読めなければ null。「同じ内容のグループがある」と言い切る判定（結果不明の作成・複製の解消）は、
 * これが null でない行だけを候補にする。null の行は一致とも別物とも言わない。
 */
export function fullPermissionNames(group: object): readonly string[] | null {
  const value = parse(permissionGroupFingerprint(group))!
  const inScope = contentValue(value, 'permissions')
  if (!Array.isArray(inScope) || value.outOfScope === null) return null
  return [...namesOf(inScope), ...value.outOfScope]
}

/** 2 つの指紋の保存内容が同じか。片方で範囲外が隠れていれば、範囲外は比べられないので違いにしない。 */
export function sameGroupContent(seen: string, latest: string): boolean {
  const a = parse(seen)
  const b = parse(latest)
  if (!a || !b) return seen === latest
  if (JSON.stringify(a.content) !== JSON.stringify(b.content)) return false
  return a.outOfScope === null || b.outOfScope === null
    || JSON.stringify(a.outOfScope) === JSON.stringify(b.outOfScope)
}

/** 内容が同じと確かめた後の基準。範囲外まで見えた値を手放さない（隠れた取り直しで、後の変化を見落とさない）。 */
export function refreshedBaseline(previous: string, latest: string): string {
  return parse(latest)?.outOfScope === null ? previous : latest
}

export interface GroupContentChange {
  readonly name?: readonly [string, string]
  readonly targetRole?: readonly [string, string]
  readonly added: readonly string[]
  readonly removed: readonly string[]
  /** 今の権限。応答に含まれず分からなければ null。 */
  readonly current: readonly string[] | null
  /** 名前を出せない権限がある（応答から隠れている・画面で出さない）。 */
  readonly hidden: boolean
}

/**
 * 同意の根拠に見せる内容。`previous`（前に見た内容の指紋）があれば差分も返す。範囲外の権限は、前と今の両方で
 * 見えているときだけ差分にする（隠れていて分からなかったものを「追加」と言わない）。
 */
export function groupContentChange(
  previous: string | undefined,
  group: object,
  hideNames: readonly string[] = [],
): GroupContentChange {
  const before = previous ? parse(previous) : null
  const after = parse(permissionGroupFingerprint(group))!
  const shown = (names: readonly string[]) => names.filter(name => !hideNames.includes(name))
  const namesIn = (value: Fingerprint, both: boolean) =>
    [...namesOf(contentValue(value, 'permissions')), ...(both ? value.outOfScope ?? [] : [])]
  const known = (value: Fingerprint) => Array.isArray(contentValue(value, 'permissions'))
  const current = known(after) ? namesIn(after, true) : null
  const changedText = (key: string): readonly [string, string] | undefined => {
    if (!before) return undefined
    const from = String(contentValue(before, key) ?? '')
    const to = String(contentValue(after, key) ?? '')
    return from === to ? undefined : [from, to]
  }
  const comparable = !!before && known(before) && known(after)
  const both = comparable && before.outOfScope !== null && after.outOfScope !== null
  const earlier = comparable ? namesIn(before, both) : []
  const later = comparable ? namesIn(after, both) : []
  return {
    name: changedText('name'),
    targetRole: changedText('targetRole'),
    added: shown(later.filter(name => !earlier.includes(name))),
    removed: shown(earlier.filter(name => !later.includes(name))),
    current: current && shown(current),
    hidden: after.outOfScope === null || (current !== null && shown(current).length !== current.length),
  }
}

/**
 * 一覧に出す権限の件数。分かる事実だけを言い切る: 権限が取得できなければ件数は不明（`count_unknown`）、応答から
 * 隠れている権限があれば、見えている分だけ（`count_partial`）か、あることだけ（`count_hidden`）。
 */
export function permissionCountSummary(group: object): {
  key: 'count' | 'count_partial' | 'count_hidden' | 'count_unknown'
  count: number
} {
  const { current, hidden } = groupContentChange(undefined, group)
  if (current === null) return { key: 'count_unknown', count: 0 }
  const count = current.length
  if (!hidden) return { key: 'count', count }
  return { key: count > 0 ? 'count_partial' : 'count_hidden', count }
}
