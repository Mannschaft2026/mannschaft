// @vitest-environment node
import { loadNuxtConfig } from '@nuxt/kit'
import { describe, expect, it } from 'vitest'

async function resolvePlugins(envName: string, isServer: boolean) {
  const nuxt = await loadNuxtConfig({ envName, dotenv: false, rcFile: false, globalRc: false })
  const config = { plugins: [] }
  await nuxt.hooks?.['vite:configResolved']?.(config, { isServer, isClient: !isServer })
  return config.plugins as { transform: (code: string, id: string, options?: { ssr: boolean }) => unknown }[]
}

describe('PrimeVue 遅延コンポーネントのソースマップ', () => {
  it('開発クライアントの Nuxt 生成コードだけ本体のマップを継承しない', async () => {
    const [plugin] = await resolvePlugins('development', false)
    expect(plugin).toMatchObject({ apply: 'serve', enforce: 'post' })
    const path = '/app/node_modules/primevue/button/index.mjs'
    const id = path + '?nuxt_component=async&nuxt_component_name=Button&nuxt_component_export=default'
    const code = `import { defineAsyncComponent } from "vue"
export default defineAsyncComponent(() => import("${path}").then(r => r["default"] || r.default || r))`
    expect(plugin!.transform(code, id)).toEqual({ code, map: { mappings: '' } })
    expect(plugin!.transform(code, id, { ssr: true })).toBeUndefined()
    expect(plugin!.transform(code, path)).toBeUndefined()
    expect(plugin!.transform(code, id.replace('async', 'client'))).toBeUndefined()
    expect(plugin!.transform(code + '\nexport const other = 1', id)).toBeUndefined()
    expect(plugin!.transform(code.replace('button', 'input'), id)).toBeUndefined()
    expect(plugin!.transform(code.replace('primevue', 'other'), id.replace('primevue', 'other'))).toBeUndefined()
  })

  it.each([['development', true], ['production', false], ['test', false]] as const)(
    '%s（SSR=%s）でプラグインを追加しない', async (envName, isServer) => {
      expect(await resolvePlugins(envName, isServer)).toEqual([])
    },
  )
})
