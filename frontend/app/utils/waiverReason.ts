/** Java String.strip と同じ空白集合をcode pointで評価する。 */
export function stripWaiverReason(value: string): string {
  const chars = Array.from(value)
  const whitespace = (ch: string) => {
    const code = ch.codePointAt(0)!
    return (code >= 0x09 && code <= 0x0d) || (code >= 0x1c && code <= 0x20) ||
      code === 0x1680 || (code >= 0x2000 && code <= 0x2006) ||
      (code >= 0x2008 && code <= 0x200a) || code === 0x2028 || code === 0x2029 ||
      code === 0x205f || code === 0x3000
  }
  let start = 0; let end = chars.length
  while (start < end && whitespace(chars[start]!)) start++
  while (end > start && whitespace(chars[end - 1]!)) end--
  return chars.slice(start, end).join('')
}
