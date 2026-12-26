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
  content.push(['permissions', inScope])
  // 権限が未取得の応答は、空の権限とは区別する。
  content.push(['permissionsKnown', Array.isArray(source.permissions)])
  const hidden = source.restrictedByExtendedScope === true && outOfScope.length === 0
  return JSON.stringify({ content, outOfScope: hidden ? null : outOfScope } satisfies Fingerprint)
}

const parse = (fingerprint: string): Fingerprint | null =>
  fingerprint ? JSON.parse(fingerprint) as Fingerprint : null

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
