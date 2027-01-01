import path from 'node:path'
import vuePlugin from '@vitejs/plugin-vue'
import Unimport from 'unimport/unplugin'
import { build, type Plugin } from 'vite'

/**
 * 実物の PublicPostDetail.vue と sanitizeHtml.ts を、サーバー用・ブラウザ用に別々にビルドする（CMP-261227-0406）。
 *
 * Vitest の Nuxt 環境は `import.meta.server` を false に焼き込むため、部品の import ではサーバーの分岐を通れない。
 * - `server`: サーバー描画用（CommonJS。vue は外部参照）
 * - `client`: ブラウザ用の部品だけ（CommonJS。vue は外部参照）
 * - `browser`: 実ブラウザへそのまま注入できる一式（vue を含む IIFE）。`window.__publicPost.mount(props)` で hydrate する
 */
export type PublicPostDetailTarget = 'server' | 'client' | 'browser'

const app = path.resolve(process.cwd(), 'app')
const ENTRY = '\0sanitize-entry'
const STUBS = '\0sanitize-stubs'
/** Vitest の Nuxt 設定は、この文字列に書いた定義名まで置き換えるので、つないで書く。 */
const META = ['import', 'meta'].join('.')

// htmlToPlainText が未実装でもビルドを通し、該当のテストだけを赤くするため名前空間で取り込む。
const COMPONENT_ENTRY = `import PublicPostDetail from '~/components/public/PublicPostDetail.vue'
import * as sanitize from '~/utils/sanitizeHtml'
export default { ...sanitize, PublicPostDetail }`

const BROWSER_ENTRY = `import { createSSRApp, h } from 'vue'
import PublicPostDetail from '~/components/public/PublicPostDetail.vue'
export default {
  mount(post) {
    const app = createSSRApp({ render: () => h(PublicPostDetail, { post }) })
    app.component('PublicAuthorIdentityBadge', { render: () => h('span', '投稿者') })
    app.mount('#app')
  },
}`

function virtualModules(entry: string): Plugin {
  return {
    name: 'sanitize-virtual',
    resolveId: id => (id === 'sanitize-entry' ? ENTRY : id === 'sanitize-stubs' ? STUBS : null),
    load: id => (id === ENTRY
      ? entry
      : id === STUBS
        ? `export const useI18n = () => ({ t: key => key })
export const useDatetime = () => ({ formatDate: value => value })`
        : null),
  }
}

export async function bundlePublicPostDetail(target: PublicPostDetailTarget): Promise<string> {
  const isServer = target === 'server'
  const isBrowser = target === 'browser'
  const result = await build({
    configFile: false,
    envFile: false,
    logLevel: 'silent',
    mode: 'development',
    define: {
      ...Object.fromEntries([[`${META}.server`, String(isServer)], [`${META}.client`, String(!isServer)]]),
      // hydration mismatch の警告は開発ビルドだけが出す。
      ...(isBrowser ? { 'process.env.NODE_ENV': '"development"' } : {}),
    },
    resolve: { alias: { '~': app, '@': app } },
    plugins: [
      virtualModules(isBrowser ? BROWSER_ENTRY : COMPONENT_ENTRY),
      vuePlugin(),
      // Nuxt の自動 import のうち、この部品が使いうるものだけを解決する。
      Unimport.vite({
        presets: ['vue'],
        imports: [
          { name: 'useI18n', from: 'sanitize-stubs' },
          { name: 'useDatetime', from: 'sanitize-stubs' },
          { name: 'useHydrated', from: '~/composables/useHydrated' },
          { name: 'sanitizeHtml', from: '~/utils/sanitizeHtml' },
          { name: 'htmlToPlainText', from: '~/utils/sanitizeHtml' },
        ],
      }),
    ],
    build: {
      write: false,
      minify: false,
      ssr: isServer,
      lib: isServer ? undefined : { entry: 'sanitize-entry', name: '__publicPost', formats: [isBrowser ? 'iife' : 'cjs'] },
      rollupOptions: {
        input: 'sanitize-entry',
        external: isBrowser ? [] : ['vue', 'vue/server-renderer', 'dompurify'],
        output: { format: isBrowser ? 'iife' : 'cjs', name: '__publicPost', exports: 'default' },
      },
    },
  })
  const output = (Array.isArray(result) ? result : [result]).flatMap(r => ('output' in r ? r.output : []))
  const chunk = output.find(o => o.type === 'chunk')
  if (chunk?.type !== 'chunk') throw new Error('部品のビルド結果がありません')
  return chunk.code
}
