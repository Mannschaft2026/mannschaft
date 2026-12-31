// @vitest-environment node
import { loadNuxtConfig } from '@nuxt/kit'
import type { Component, NuxtApp, NuxtTemplate } from 'nuxt/schema'
import { describe, expect, it } from 'vitest'

const button = { pascalName: 'Button', filePath: 'primevue/button', mode: 'all', global: true, export: 'default' } as Component
const source = `import { LazyButton, LazyOther, Sync } from '#components'
const lazyGlobalComponents = [
  ["Button", LazyButton],
  ["Other", LazyOther],
  ["Sync", Sync]
]`

async function prepare(envName = 'development') {
  const nuxt = await loadNuxtConfig({ envName, dotenv: false, rcFile: false, globalRc: false })
  const plugin: NuxtTemplate = { filename: 'components.plugin.mjs', getContents: ({ app }) => app.dir }
  const app = { templates: [plugin], components: [] as Component[] } as NuxtApp
  await nuxt.hooks?.['app:templates']?.(app)
  const wrapped = plugin.getContents!
  await nuxt.hooks?.['app:templates']?.(app)
  expect(plugin.getContents).toBe(wrapped)
  return (dir: string, components = [button]) =>
    wrapped({ app: { ...app, components, dir } } as Parameters<typeof wrapped>[0])
}

describe('PrimeVue のグローバル遅延登録', () => {
  it('開発時だけ遅延読込を登録元にまとめ、他の登録と一覧を維持する', async () => {
    const generate = await prepare()
    const result = await generate(source)
    expect(result).toContain("import { LazyOther, Sync } from '#components'")
    expect(result).toContain('const LazyButton = defineAsyncComponent(() => import("primevue/button").then(r => r.default || r))')
    expect(result.slice(result.indexOf('const lazyGlobalComponents'))).toBe(source.slice(source.indexOf('const lazyGlobalComponents')))
    const only = await generate(source.replace(', LazyOther, Sync', ''))
    expect(only).not.toContain('#components')
    expect(await generate(result)).toBe(result)
  })

  it('再生成時の対象外・名前の衝突・未知の書式は元のままにする', async () => {
    const generate = await prepare()
    for (const changes of [{ filePath: 'other/button' }, { global: false }, { mode: 'client' }, { export: 'Named' }] as const) {
      expect(await generate(source, [{ ...button, ...changes }])).toBe(source)
    }
    expect(await generate(source, [button, button])).toBe(source)
    const unknown = source.replace('LazyButton,', 'LazyButton as Alias,')
    expect(await generate(unknown)).toBe(unknown)
  })

  it.each(['production', 'test'])('%s は変更しない', async envName => {
    const generate = await prepare(envName)
    expect(await generate(source)).toBe(source)
  })
})
