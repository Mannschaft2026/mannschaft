import { deepCopy } from '@intlify/shared'
import type { Composer, LocaleMessageValue, VueMessageType } from 'vue-i18n'

type MessageTarget = Pick<Composer, 'getLocaleMessage' | 'mergeLocaleMessage' | 'setLocaleMessage'>
interface MessageApp {
  $i18n: MessageTarget
}
interface InitialLocaleSwitch {
  context: unknown
  newLocale: string
  initialSetup: boolean
}

// no_prefixでは後続の切替でもinitialSetupがtrueになり得るため、appごとに一度だけ扱う。
const initializedApps = new WeakSet<MessageApp>()
const pendingRestores = new WeakMap<MessageApp, () => void>()

export function restoreInitialLocaleMessages(context: MessageApp): void {
  pendingRestores.get(context)?.()
}

/** 最初のロードの空辞書だけ、Vue Proxyへの再帰的な書込みを避けて登録する。 */
export function optimizeInitialLocaleMessages(event: InitialLocaleSwitch): void {
  // Nuxt i18nのhook型はcontextを汎用にしているが、実行時にはNuxtAppを渡す。
  const context = event.context as MessageApp
  if (initializedApps.has(context)) return
  initializedApps.add(context)
  if (!event.initialSetup) return

  const i18n = context.$i18n
  const originalMerge = i18n.mergeLocaleMessage
  let active = true
  const restore = (): void => {
    active = false
    // 待ち時間に別pluginが置いた関数は上書きしない。
    if (i18n.mergeLocaleMessage === merge) i18n.mergeLocaleMessage = originalMerge
    pendingRestores.delete(context)
  }
  const merge: MessageTarget['mergeLocaleMessage'] = (locale, message) => {
    if (!active || locale !== event.newLocale) {
      return originalMerge.call(i18n, locale, message)
    }
    // コピーや登録が失敗しても、通常のmergeを残す。
    restore()
    // 非同期ロードの間に追加された既存訳は、元のmergeで保持する。
    if (Object.keys(i18n.getLocaleMessage(locale)).length > 0) {
      return originalMerge.call(i18n, locale, message)
    }
    const copied: Record<string, LocaleMessageValue<VueMessageType>> = {}
    // vue-i18nと同じコピー規則で、入力辞書・配列・ASTの参照を分離する。
    deepCopy(message, copied)
    i18n.setLocaleMessage(locale, copied)
  }
  pendingRestores.set(context, restore)
  i18n.mergeLocaleMessage = merge
}
