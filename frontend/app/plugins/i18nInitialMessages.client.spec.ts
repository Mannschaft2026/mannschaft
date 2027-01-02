// @vitest-environment happy-dom
import { createHooks } from 'hookable'
import { createI18n } from 'vue-i18n'
import { describe, expect, it, vi } from 'vitest'
import plugin from './i18nInitialMessages.client'

const runtime = vi.hoisted(() => ({ context: {} }))
vi.mock('#app', () => ({
  defineNuxtPlugin: <T>(plugin: T): T => plugin,
  useNuxtApp: () => runtime.context,
}))

function runtimeApp() {
  const i18n = createI18n<[Record<string, string>], 'ja', false>({
    legacy: false,
    locale: 'ja',
    messages: { ja: {} },
  }).global
  const merge = vi.spyOn(i18n, 'mergeLocaleMessage')
  const set = vi.spyOn(i18n, 'setLocaleMessage')
  const context = { $i18n: i18n }
  const hooks = createHooks()
  hooks.addHooks(plugin.hooks ?? {})
  return { i18n, merge, set, context, hooks }
}

describe('宣言hookを初回i18nロード前に登録するclient plugin', () => {
  it('setupを待たず初期ロードへ適用し、app:createdで未使用のラッパを戻す', async () => {
    const target = runtimeApp()

    await target.hooks.callHook('i18n:beforeLocaleSwitch', {
      context: target.context,
      oldLocale: 'ja',
      newLocale: 'ja',
      initialSetup: true,
    })

    expect(target.i18n.mergeLocaleMessage).not.toBe(target.merge)
    runtime.context = target.context

    await target.hooks.callHook('app:created')

    expect(target.i18n.mergeLocaleMessage).toBe(target.merge)
  })

  it('別appでも初回ロードを捕捉し、以後initialSetupがtrueでも再適用しない', async () => {
    for (const target of [runtimeApp(), runtimeApp()]) {
      const event = {
        context: target.context,
        oldLocale: 'ja',
        newLocale: 'ja',
        initialSetup: true,
      }

      await target.hooks.callHook('i18n:beforeLocaleSwitch', event)
      target.i18n.mergeLocaleMessage('ja', { greeting: 'こんにちは' })

      expect(target.set).toHaveBeenCalledOnce()
      expect(target.i18n.mergeLocaleMessage).toBe(target.merge)
      await target.hooks.callHook('i18n:beforeLocaleSwitch', event)

      expect(target.i18n.mergeLocaleMessage).toBe(target.merge)
    }
  })

  it('初期化エラー時にもラッパを戻す', async () => {
    const target = runtimeApp()

    await target.hooks.callHook('i18n:beforeLocaleSwitch', {
      context: target.context,
      oldLocale: 'ja',
      newLocale: 'ja',
      initialSetup: true,
    })
    runtime.context = target.context

    await target.hooks.callHook('app:error', new Error('startup failed'))

    expect(target.i18n.mergeLocaleMessage).toBe(target.merge)
  })
})
