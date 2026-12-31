import { AUTOMATIC_WRITE } from '~/utils/maintenance'
import type {
  ConfirmableNotificationSettings,
  ConfirmableNotificationSummary,
  ConfirmableNotificationDetail,
  ConfirmableNotificationRecipientPage,
  ConfirmableNotificationTemplate,
  ConfirmableRecipientGroup,
  ConfirmableNotificationSendAccepted,
  ConfirmableRecipientPreview,
  ConfirmableRecipientPreviewRequest,
  CreateConfirmableNotificationRequest,
  CreateConfirmableRecipientGroupRequest,
  UpdateConfirmableNotificationSettingsRequest,
  CreateConfirmableNotificationTemplateRequest,
  ConfirmableNotificationDraftSummary,
  ConfirmableNotificationDraftDetail,
  ConfirmableNotificationDraftSaveRequest,
  ConfirmableNotificationDraftUpdateRequest,
  MyConfirmableNotification,
} from '~/types/confirmable'

export function useConfirmableNotificationApi() {
  const api = useApi()

  /**
   * スコープタイプに応じた通知ベースURLを生成する
   * TEAM: /api/v1/teams/{scopeId}/confirmable-notifications
   * ORGANIZATION: /api/v1/organizations/{scopeId}/confirmable-notifications
   */
  function buildBaseUrl(scopeType: 'TEAM' | 'ORGANIZATION', scopeId: string): string {
    const prefix = scopeType === 'TEAM' ? 'teams' : 'organizations'
    return `/api/v1/${prefix}/${scopeId}/confirmable-notifications`
  }

  /**
   * スコープタイプに応じた設定URLを生成する
   * TEAM: /api/v1/teams/{scopeId}/confirmable-notification-settings
   * ORGANIZATION: /api/v1/organizations/{scopeId}/confirmable-notification-settings
   */
  function buildSettingsUrl(scopeType: 'TEAM' | 'ORGANIZATION', scopeId: string): string {
    const prefix = scopeType === 'TEAM' ? 'teams' : 'organizations'
    return `/api/v1/${prefix}/${scopeId}/confirmable-notification-settings`
  }

  /**
   * スコープタイプに応じたテンプレートURLを生成する
   * TEAM: /api/v1/teams/{scopeId}/confirmable-notification-templates
   * ORGANIZATION: /api/v1/organizations/{scopeId}/confirmable-notification-templates
   */
  function buildTemplateBaseUrl(scopeType: 'TEAM' | 'ORGANIZATION', scopeId: string): string {
    const prefix = scopeType === 'TEAM' ? 'teams' : 'organizations'
    return `/api/v1/${prefix}/${scopeId}/confirmable-notification-templates`
  }

  function buildRecipientGroupBaseUrl(scopeType: 'TEAM' | 'ORGANIZATION', scopeId: string): string {
    const prefix = scopeType === 'TEAM' ? 'teams' : 'organizations'
    return `/api/v1/${prefix}/${scopeId}/confirmable-recipient-groups`
  }

  // === Settings ===

  /** 確認通知設定を取得する（存在しない場合はデフォルト値で作成） */
  async function getSettings(scopeType: 'TEAM' | 'ORGANIZATION', scopeId: string) {
    return api<{ data: ConfirmableNotificationSettings }>(buildSettingsUrl(scopeType, scopeId))
  }

  /** 確認通知設定を更新する */
  async function updateSettings(
    scopeType: 'TEAM' | 'ORGANIZATION',
    scopeId: string,
    data: UpdateConfirmableNotificationSettingsRequest,
  ) {
    return api<{ data: ConfirmableNotificationSettings }>(buildSettingsUrl(scopeType, scopeId), {
      method: 'PUT',
      body: data,
    })
  }

  // === Notifications ===

  /** 確認通知を送信する */
  async function sendNotification(
    scopeType: 'TEAM' | 'ORGANIZATION',
    scopeId: string,
    data: CreateConfirmableNotificationRequest,
  ) {
    return api<{ data: ConfirmableNotificationSendAccepted }>(buildBaseUrl(scopeType, scopeId), {
      method: 'POST',
      body: data,
    })
  }

  /** 確認通知一覧を取得する */
  async function listNotifications(scopeType: 'TEAM' | 'ORGANIZATION', scopeId: string) {
    return api<{ data: ConfirmableNotificationSummary[] }>(buildBaseUrl(scopeType, scopeId))
  }

  /** 確認通知の詳細を取得する */
  async function getNotificationDetail(
    scopeType: 'TEAM' | 'ORGANIZATION',
    scopeId: string,
    notificationId: number,
  ) {
    return api<{ data: ConfirmableNotificationDetail }>(
      `${buildBaseUrl(scopeType, scopeId)}/${notificationId}`,
    )
  }

  /** 確認通知をキャンセルする */
  async function cancelNotification(
    scopeType: 'TEAM' | 'ORGANIZATION',
    scopeId: string,
    notificationId: number,
  ) {
    return api(`${buildBaseUrl(scopeType, scopeId)}/${notificationId}/cancel`, {
      method: 'PATCH',
    })
  }

  /** リマインダーを再送する */
  async function resendReminder(
    scopeType: 'TEAM' | 'ORGANIZATION',
    scopeId: string,
    notificationId: number,
  ) {
    return api(`${buildBaseUrl(scopeType, scopeId)}/${notificationId}/resend-reminder`, {
      method: 'POST',
    })
  }

  /** 確認通知の受信者一覧を取得する */
  async function getRecipients(
    scopeType: 'TEAM' | 'ORGANIZATION',
    scopeId: string,
    notificationId: number,
    params: { page: number; size: number; unconfirmedOnly?: boolean },
  ) {
    const query = new URLSearchParams({
      page: String(params.page),
      size: String(params.size),
      unconfirmedOnly: String(params.unconfirmedOnly ?? false),
    })
    return api<{ data: ConfirmableNotificationRecipientPage }>(
      `${buildBaseUrl(scopeType, scopeId)}/${notificationId}/recipients/page?${query.toString()}`,
    )
  }

  /** 確認通知を確認済みにする（受信者が自分自身の通知を確認する） */
  async function confirmNotification(
    scopeType: 'TEAM' | 'ORGANIZATION',
    scopeId: string,
    notificationId: number,
  ) {
    return api(`${buildBaseUrl(scopeType, scopeId)}/${notificationId}/confirm`, {
      method: 'POST',
    })
  }

  // === Personal ===

  /** 自分宛の未確認の確認通知一覧を取得する */
  async function getPendingNotifications() {
    return api<{ data: ConfirmableNotificationSummary[] }>(
      '/api/v1/me/confirmable-notifications/pending',
    )
  }

  /**
   * 自分宛ての確認通知 1 件を取得する（受信者本人の確認画面用・CMP-261002-1602）。
   * 受信者でない・除外・不存在は区別せず 404 になる。
   */
  async function getMyNotification(notificationId: number) {
    return api<{ data: MyConfirmableNotification }>(`/api/v1/me/confirmable-notifications/${notificationId}`)
  }

  /** 個人・プラットフォームスコープの自分宛て確認通知を確認済みにする */
  async function confirmPersonalNotification(notificationId: number) {
    return api(`/api/v1/me/confirmable-notifications/${notificationId}/confirm`, {
      method: 'POST',
    })
  }

  // === Templates ===

  /** テンプレート一覧を取得する */
  async function listTemplates(scopeType: 'TEAM' | 'ORGANIZATION', scopeId: string) {
    return api<{ data: ConfirmableNotificationTemplate[] }>(buildTemplateBaseUrl(scopeType, scopeId))
  }

  /** テンプレートを作成する */
  async function createTemplate(
    scopeType: 'TEAM' | 'ORGANIZATION',
    scopeId: string,
    data: CreateConfirmableNotificationTemplateRequest,
  ) {
    return api<{ data: ConfirmableNotificationTemplate }>(buildTemplateBaseUrl(scopeType, scopeId), {
      method: 'POST',
      body: data,
    })
  }

  /** テンプレートを更新する */
  async function updateTemplate(
    scopeType: 'TEAM' | 'ORGANIZATION',
    scopeId: string,
    templateId: number,
    data: CreateConfirmableNotificationTemplateRequest,
  ) {
    return api<{ data: ConfirmableNotificationTemplate }>(
      `${buildTemplateBaseUrl(scopeType, scopeId)}/${templateId}`,
      { method: 'PUT', body: data },
    )
  }

  /** テンプレートを削除する */
  async function deleteTemplate(
    scopeType: 'TEAM' | 'ORGANIZATION',
    scopeId: string,
    templateId: number,
  ) {
    return api(`${buildTemplateBaseUrl(scopeType, scopeId)}/${templateId}`, {
      method: 'DELETE',
    })
  }

  /** 送信前に同じ宛先展開を行い、重複を除いた見込み人数を取得する。 */
  async function previewRecipients(
    scopeType: 'TEAM' | 'ORGANIZATION', scopeId: string,
    data: ConfirmableRecipientPreviewRequest,
  ) {
    return api<{ data: ConfirmableRecipientPreview }>(`${buildBaseUrl(scopeType, scopeId)}/recipient-preview`, {
      method: 'POST', body: data, ...AUTOMATIC_WRITE,
    })
  }

  async function listRecipientGroups(scopeType: 'TEAM' | 'ORGANIZATION', scopeId: string) {
    return api<{ data: ConfirmableRecipientGroup[] }>(buildRecipientGroupBaseUrl(scopeType, scopeId))
  }

  async function createRecipientGroup(
    scopeType: 'TEAM' | 'ORGANIZATION',
    scopeId: string,
    data: CreateConfirmableRecipientGroupRequest,
  ) {
    return api<{ data: ConfirmableRecipientGroup }>(buildRecipientGroupBaseUrl(scopeType, scopeId), {
      method: 'POST', body: data,
    })
  }

  async function updateRecipientGroup(
    scopeType: 'TEAM' | 'ORGANIZATION', scopeId: string, groupId: string,
    data: CreateConfirmableRecipientGroupRequest,
  ) {
    return api<{ data: ConfirmableRecipientGroup }>(`${buildRecipientGroupBaseUrl(scopeType, scopeId)}/${groupId}`, {
      method: 'PUT', body: data,
    })
  }

  async function deleteRecipientGroup(scopeType: 'TEAM' | 'ORGANIZATION', scopeId: string, groupId: string) {
    return api(`${buildRecipientGroupBaseUrl(scopeType, scopeId)}/${groupId}`, { method: 'DELETE' })
  }

  // === Drafts（CMP-261126-1558） ===

  /** 自分の下書き一覧（updatedAt 降順） */
  async function listDrafts(scopeType: 'TEAM' | 'ORGANIZATION', scopeId: string): Promise<{ data: ConfirmableNotificationDraftSummary[] }> {
    return api(`${buildBaseUrl(scopeType, scopeId)}/drafts`)
  }

  /** 下書きを作成する（201。スコープ×作成者ごとに10件まで） */
  async function createDraft(
    scopeType: 'TEAM' | 'ORGANIZATION', scopeId: string, data: ConfirmableNotificationDraftSaveRequest,
  ): Promise<{ data: ConfirmableNotificationDraftDetail }> {
    return api(`${buildBaseUrl(scopeType, scopeId)}/drafts`, { method: 'POST', body: data })
  }

  /** 下書きの全項目と version を取得する */
  async function getDraft(
    scopeType: 'TEAM' | 'ORGANIZATION', scopeId: string, draftId: string,
  ): Promise<{ data: ConfirmableNotificationDraftDetail }> {
    return api(`${buildBaseUrl(scopeType, scopeId)}/drafts/${draftId}`)
  }

  /** 下書きを更新する（baseVersion 必須。食い違えば 409 VERSION_CONFLICT） */
  async function updateDraft(
    scopeType: 'TEAM' | 'ORGANIZATION', scopeId: string, draftId: string, data: ConfirmableNotificationDraftUpdateRequest,
  ): Promise<{ data: ConfirmableNotificationDraftDetail }> {
    return api(`${buildBaseUrl(scopeType, scopeId)}/drafts/${draftId}`, { method: 'PUT', body: data })
  }

  /** 下書きを削除する（204） */
  async function deleteDraft(scopeType: 'TEAM' | 'ORGANIZATION', scopeId: string, draftId: string): Promise<void> {
    return api(`${buildBaseUrl(scopeType, scopeId)}/drafts/${draftId}`, { method: 'DELETE' })
  }

  return {
    listDrafts,
    createDraft,
    getDraft,
    updateDraft,
    deleteDraft,
    getSettings,
    updateSettings,
    sendNotification,
    previewRecipients,
    listNotifications,
    getNotificationDetail,
    cancelNotification,
    resendReminder,
    getRecipients,
    confirmNotification,
    getPendingNotifications,
    getMyNotification,
    confirmPersonalNotification,
    listTemplates,
    createTemplate,
    updateTemplate,
    deleteTemplate,
    listRecipientGroups,
    createRecipientGroup,
    updateRecipientGroup,
    deleteRecipientGroup,
  }
}
