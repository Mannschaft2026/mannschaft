// ネイティブ confirm() の代替。PrimeVue useConfirm をラップ
export function useConfirmDialog() {
  const confirm = useConfirm()

  function confirmAction(options: {
    message: string
    header?: string
    onAccept: () => void | Promise<void>
    onReject?: () => void
  }) {
    // PrimeVue は閉じる動きの間もボタンを受け付けるので、連打で処理を二重に走らせない
    let settled = false
    const once = (action?: () => void | Promise<void>) => () => {
      if (settled) return
      settled = true
      return action?.()
    }
    confirm.require({
      message: options.message,
      header: options.header ?? '確認',
      icon: 'pi pi-exclamation-triangle',
      rejectClass: 'p-button-text',
      acceptClass: 'p-button-danger',
      accept: once(options.onAccept),
      reject: once(options.onReject),
    })
  }

  return { confirmAction }
}
