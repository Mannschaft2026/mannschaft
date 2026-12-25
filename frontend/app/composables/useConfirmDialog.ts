/** 直近に出した、まだ答えの出ていない確認。確認ダイアログは画面に1つなので、全利用者で共有する。 */
let current: { settled: boolean } | null = null

// ネイティブ confirm() の代替。PrimeVue useConfirm をラップ
export function useConfirmDialog() {
  const confirm = useConfirm()
  let own: { settled: boolean } | null = null

  function confirmAction(options: {
    message: string
    header?: string
    acceptLabel?: string
    rejectLabel?: string
    onAccept: () => void | Promise<void>
    onReject?: () => void
  }) {
    const request = { settled: false }
    own = request
    current = request
    /** 閉じるアニメーション中もボタンは押せるので、最初の答えだけを採る。 */
    const settle = (action?: () => void | Promise<void>) => {
      if (request.settled) return
      request.settled = true
      return action?.()
    }
    confirm.require({
      message: options.message,
      header: options.header ?? '確認',
      icon: 'pi pi-exclamation-triangle',
      acceptLabel: options.acceptLabel,
      rejectLabel: options.rejectLabel,
      rejectClass: 'p-button-text',
      acceptClass: 'p-button-danger',
      accept: () => settle(options.onAccept),
      reject: () => settle(options.onReject),
      // × や Esc で閉じたとき（onReject は呼ばれない）
      onHide: () => settle(),
    })
  }

  /** この呼び出し元が出した確認がまだ答え待ちなら、承諾もキャンセルもせずに閉じる。他の確認は閉じない。 */
  function closeConfirm() {
    if (!own || own.settled || own !== current) return
    own.settled = true
    confirm.close()
  }

  return { confirmAction, closeConfirm }
}
