/**
 * 表示版の絞り込み・対象ロールの変更などで<b>自動的に</b>選択から外れた ID の記録（陣 A4-7 T3b＋T11、CMP-261217-2355）。
 *
 * 不変条件: 利用者が自分で外した ID だけが、保存で消えてよい。表示版の絞り込み（閉鎖中に範囲外の権限がカタログから消える等）や対象ロールの変更（課金権限は副管理者向けだけ等）で
 * 自動的に選べなくなって外れた ID は、閉鎖中に何を編集しても、再び選べるようになったときに選択へ戻す。
 * 「自動で外れた」（本記録）と「利用者が外した」（記録しない。{@link AutoHiddenSelection.userChanged} で記録から消す）を区別する。
 *
 * 権限グループの作成・編集のダイアログ（`TeamPermissionGroupFormDialog`。team・org・admin の 3 画面が共用）が、
 * 入力の自動調整の唯一の入口（`adjustInput`）からだけ呼ぶ。
 */
export interface AutoHiddenSelection {
  /**
   * 自動調整の結果を記録し、戻すべき ID を戻した選択を返す。
   *
   * @param before     調整の前の選択
   * @param after      調整で選べなくなった分を外した選択
   * @param choosable  いま選べる ID か（カタログに出ていて、対象ロールに付与できる）
   * @returns `ids` は戻した後の選択、`restored` は記録から戻した ID
   */
  reconcile(before: ReadonlySet<number>, after: ReadonlySet<number>, choosable: (id: number) => boolean):
  { ids: Set<number>, restored: number[] }
  /** 利用者がその ID を付け外しした（以後は利用者の選択が正。記録から消す）。 */
  userChanged(id: number): void
  /** 入力を捨てた（開き直し・対象の変更）。 */
  clear(): void
  /**
   * 退避していた入力へ戻した（開放を確認できない間の自動調整を取り消した）。退避した時点の記録を、今の記録に足す
   * （退避の後に自動で外れた分も、退避の前に自動で外れていた分も失わない）。
   */
  restore(saved: ReadonlySet<number>): void
  /** 記録中の ID（試験・診断用）。 */
  readonly hidden: ReadonlySet<number>
}

export function createAutoHiddenSelection(): AutoHiddenSelection {
  let hidden = new Set<number>()
  return {
    reconcile(before, after, choosable) {
      const dropped = [...before].filter(id => !after.has(id) && !choosable(id))
      const next = new Set([...hidden, ...dropped])
      const restored = [...next].filter(id => choosable(id) && !after.has(id))
      hidden = new Set([...next].filter(id => !choosable(id)))
      return { ids: new Set([...after, ...restored]), restored }
    },
    userChanged(id) {
      if (!hidden.has(id)) return
      hidden = new Set([...hidden].filter(other => other !== id))
    },
    clear() {
      hidden = new Set()
    },
    restore(saved) {
      hidden = new Set([...hidden, ...saved])
    },
    get hidden() {
      return hidden
    },
  }
}
