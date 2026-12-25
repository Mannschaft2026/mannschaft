/**
 * 利用者が画面で見て同意の根拠にした権限グループの内容の指紋（陣 A4-7 T8a。CMP-261217-2355）。
 * 送る直前の照合・取り直し後の見比べは、すべてこれで比べる。
 *
 * 項目を足し忘れないように、挙げた項目を比べるのではなく、内容でない項目（作成・更新日時）以外の全項目を含める。
 * 並び順は比べず、値なし（未指定・null・false・空配列）は同じとみなす。
 */
const NOT_CONTENT = ['createdAt', 'updatedAt']

export function permissionGroupFingerprint(group: object): string {
  const entries = Object.entries(group)
    .filter(([key, value]) => !NOT_CONTENT.includes(key)
      && value !== undefined && value !== null && value !== false && !(Array.isArray(value) && value.length === 0))
    .map(([key, value]): [string, unknown] => [key, Array.isArray(value) ? [...value].sort() : value])
    .sort(([a], [b]) => (a < b ? -1 : 1))
  return JSON.stringify(entries)
}
