/**
 * 権限グループの同意の基準（陣 A4-7 T8a。CMP-261217-2355）。
 *
 * 不変条件: 差分の基準は、常に利用者がその操作の直前に見て同意しようとした内容にする。利用者の操作（選ぶ・送る）は
 * その内容へ必ず進め、操作でない取り直しは書き換えない。基準を持つ画面は、ここを通してだけ読み書きする。
 */
import { permissionGroupFingerprint, refreshedBaseline } from '~/utils/permissionGroupFingerprint'

interface ConsentGroup {
  id: number
  name: string
}

export function useConsentBasis() {
  const entries = shallowReactive(new Map<number, { fingerprint: string, name: string }>())
  const set = (group: ConsentGroup) =>
    entries.set(group.id, { fingerprint: permissionGroupFingerprint(group), name: group.name })
  return {
    /** 利用者がこの内容を見て操作した（選んだ・送ろうとして食い違いが確定した）。 */
    agree: set,
    /** 開いたときに見せた内容。基準があれば変えない。 */
    initial(group: ConsentGroup): void {
      if (!entries.has(group.id)) set(group)
    },
    /** 今の内容が基準と同じと確かめた。範囲外まで見えた値は手放さない。 */
    confirm(group: ConsentGroup): void {
      const seen = entries.get(group.id)
      if (seen) entries.set(group.id, { ...seen, fingerprint: refreshedBaseline(seen.fingerprint, permissionGroupFingerprint(group)) })
    },
    fingerprint: (id: number): string | undefined => entries.get(id)?.fingerprint,
    name: (id: number): string | undefined => entries.get(id)?.name,
    forget: (id: number): void => {
      entries.delete(id)
    },
    clear: (): void => entries.clear(),
  }
}
