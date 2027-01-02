import { describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { defineComponent, h, nextTick, ref } from 'vue'

/**
 * CMP-261216-1827 AC-22（vitest）: useSeoPublicPage の enabled。中身が取れていない（503）間は canonical・hreflang・JSON-LD を
 * 出さず、取れたら出す（JSON-LD の script も同じ）。省略時は従来どおり常に出す。
 */
function jsonLdScripts(): Element[] {
  return [...document.head.querySelectorAll('script[type="application/ld+json"]')]
}

async function settle() {
  await nextTick()
  await new Promise(r => setTimeout(r, 30))
}

describe('useSeoPublicPage enabled', () => {
  it('AC-22 enabled が false の間は canonical・hreflang を出さず、true になったら出す', async () => {
    const enabled = ref(false)
    const C = defineComponent({
      setup() {
        useSeoPublicPage({ canonicalPath: '/public/x-enabled', title: 't', description: 'd', jsonLd: { a: 1 }, enabled: () => enabled.value })
        return () => h('div')
      },
    })
    const w = await mountSuspended(C)
    await settle()
    expect(document.head.querySelector('link[rel="canonical"][href$="/public/x-enabled"]')).toBeNull()
    expect(document.head.querySelector('link[hreflang="x-default"][href$="/public/x-enabled"]')).toBeNull()
    expect(jsonLdScripts()).toHaveLength(0)
    enabled.value = true
    await settle()
    // JSON-LD の script が出ること（中身は確かめない: 既存の `children` 指定は compatibilityVersion 4 の unhead では
    // 本文にならず属性になる。別の不具合として報告済み。ここでは enabled に従って出る・出ないだけを確かめる）
    expect(jsonLdScripts()).toHaveLength(1)
    expect(document.head.querySelector('link[rel="canonical"][href$="/public/x-enabled"]')).not.toBeNull()
    expect(document.head.querySelector('link[hreflang="en"][href$="/public/x-enabled?lang=en"]')).not.toBeNull()
    w.unmount()
  })

  it('AC-22 enabled を省略すると常に出す（既存の公開ページの挙動）', async () => {
    const C = defineComponent({
      setup() {
        useSeoPublicPage({ canonicalPath: '/public/x-default', title: 't', description: 'd' })
        return () => h('div')
      },
    })
    const w = await mountSuspended(C)
    await settle()
    expect(document.head.querySelector('link[rel="canonical"][href$="/public/x-default"]')).not.toBeNull()
    w.unmount()
  })
})
