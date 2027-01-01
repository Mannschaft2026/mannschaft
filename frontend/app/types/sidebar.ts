export interface SidebarItem {
  /** 項目名の i18n キー。項目の識別（描画の key・可視判定の期待表）にも使うので、開閉で変えない。 */
  labelKey: string
  /**
   * 先行リリースの閉鎖中・未取得・取得失敗に表示する項目名の i18n キー（陣 A4-7 T12）。
   * 従来の項目名が範囲外の機能（料金など）に触れる項目だけに置く。開放中は labelKey を表示する。
   */
  closedLabelKey?: string
  icon: string
  /**
   * スコープ基点からの相対パス（`/organizations/{id}/` または `/teams/{id}/` に連結される）。
   * 遷移先を `absolutePath` で指定する項目は空文字にする。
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
  /**
   * 個別の可視判定。`receipt-manage` は領収書（CMP-261208-1107）: ADMIN、または RECEIPT_MANAGE を委譲された DEPUTY_ADMIN だけ
   * （moduleSlug の判定は残す）。`scope-admin-or-deputy` は対象スコープの ADMIN・DEPUTY_ADMIN 割当（BE の scopeAdminOrDeputy。
   * SYSTEM_ADMIN 単独は不可。moduleSlug の判定は残す）。権限グループ一覧（CMP-261211-1354）・住民台帳（CMP-261226-0545）のように
   * 副管理者も閲覧できる画面用。
   * `confirmable-manage` はクイック確認（CMP-261020-1531）: BE の /me/permissions.canManageConfirmable（送信・宛先プレビューの門と同じ値）。
   */
  access?: 'loyalty-operate' | 'scope-admin' | 'scope-admin-or-deputy' | 'confirmable-manage' | 'shift-manage' | 'shift-hourly-rate' | 'content-manage' | 'receipt-manage' | 'shift-budget-view' | 'jobs-manage'
  /**
   * サポーター（SUPPORTER）にも出す項目か。付いていない項目はサポーターに出さない（CMP-261226-0029。安否確認だけ）。
   * 閉鎖・機能の表示設定・モジュールの判定は、付いていてもそのまま掛かる。
   */
  supporterAccess?: true
}

export interface SidebarCategory {
  key: string
  labelKey: string
  icon: string
  items: SidebarItem[]
}
