export interface SidebarItem {
  labelKey: string
  icon: string
  /**
   * スコープ基点からの相対パス（`/organizations/{id}/` または `/teams/{id}/` に連結される）。
   * 空文字はタブ遷移アイテム（`tabNavigate` を emit する）を表す。
   * `absolutePath` を持つ項目ではこの値は使われない（慣例として空文字を入れる）。
   */
  path: string
  /**
   * スコープ配下に存在しない画面（例: `/admin/receipts` のようなスコープ横断ルート）への
   * 絶対パス。指定された場合は `path` より優先し、そのままリンク先に使う。
   */
  absolutePath?: string
  moduleSlug: string | null
  requiredRole: 'MEMBER' | 'DEPUTY_ADMIN' | 'ADMIN'
  /** この項目が属する機能フラグのキー（項目生成側が機能ゲートを明示するための付記。表示判定は呼び出し側で済ませる）。 */
  gateKey?: string
  /**
   * 個別の可視判定。`receipt-manage` は領収書（CMP-261208-1107）: ADMIN、または RECEIPT_MANAGE を委譲された DEPUTY_ADMIN だけ
   * （moduleSlug の判定は残す）。
   */
  access?: 'loyalty-operate' | 'scope-admin' | 'shift-manage' | 'shift-hourly-rate' | 'content-manage' | 'receipt-manage'
}

export interface SidebarCategory {
  key: string
  labelKey: string
  icon: string
  items: SidebarItem[]
}
