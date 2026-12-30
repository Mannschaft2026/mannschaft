/** sanitize-policy.spec.ts がブラウザへ注入する検証用の入口の型。 */
export type SanitizeOptions = { allowSvg?: boolean }
export interface Harness {
  sanitizeHtml: (dirty: string | null | undefined, options?: SanitizeOptions) => string
  /** アプリが使う DOMPurify の既定インスタンス。消毒用のフックで汚れていないことを見る。 */
  defaultPurify: { sanitize: (dirty: string) => string }
  renderMarkdown: (markdown: string) => string
  renderMarkdownWithHeadings: (markdown: string) => { html: string; headings: { id: string; text: string }[] }
}
declare global {
  interface Window {
    __sanitizeHarness: Harness
    __xss?: unknown
  }
}
