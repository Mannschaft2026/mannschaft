/**
 * 許可 IP（単一 IP アドレスまたは CIDR。IPv4 / IPv6）の入力を扱う。
 *
 * 判定の正本は BE（サイネージは `IpAllowList`。不正値は 400 `SIGNAGE_010`）。ここは送信前の簡易チェックで、
 * 明らかな書式誤り（ホスト名・範囲外のオクテット・範囲外のプレフィックス長）を手元で止めるためのもの。
 */

const IPV4_OCTET = '(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)'
const IPV4 = new RegExp(`^${IPV4_OCTET}(\\.${IPV4_OCTET}){3}$`)

const IPV6_GROUP = /^[0-9a-fA-F]{1,4}$/

/** 16bit グループの並び（末尾に IPv4 埋め込み可）を数える。不正なら -1。 */
function countIpv6Groups(part: string, allowTrailingIpv4: boolean): number {
  if (part === '') return 0
  const groups = part.split(':')
  let count = 0
  for (const [index, group] of groups.entries()) {
    if (allowTrailingIpv4 && index === groups.length - 1 && IPV4.test(group)) count += 2
    else if (IPV6_GROUP.test(group)) count += 1
    else return -1
  }
  return count
}

/** RFC 4291 のテキスト表記（`::` 省略・末尾の IPv4 埋め込みを含む）か。 */
function isIpv6(value: string): boolean {
  if (!value.includes(':')) return false
  const halves = value.split('::')
  if (halves.length > 2) return false
  if (halves.length === 1) return countIpv6Groups(value, true) === 8
  const head = countIpv6Groups(halves[0] ?? '', false)
  const tail = countIpv6Groups(halves[1] ?? '', true)
  return head >= 0 && tail >= 0 && head + tail <= 7
}

/** 単一 IP アドレス、または CIDR（IPv4 は /0〜32、IPv6 は /0〜128）か。 */
export function isIpOrCidr(value: string): boolean {
  const [address = '', prefix, ...rest] = value.split('/')
  if (rest.length > 0) return false
  const v4 = IPV4.test(address)
  const v6 = !v4 && isIpv6(address)
  if (!v4 && !v6) return false
  if (prefix === undefined) return true
  if (!/^\d{1,3}$/.test(prefix)) return false
  return Number(prefix) <= (v4 ? 32 : 128)
}

/** 改行・カンマ区切りの入力を、前後の空白を除いた空でない項目の配列にする。 */
export function parseAllowedIps(input: string): string[] {
  return input
    .split(/[\n,]/)
    .map(item => item.trim())
    .filter(item => item.length > 0)
}
