import type { Ref } from 'vue'

/**
 * TEAM・ORGANIZATION のタイムラインで、画面に操作の入口を出してよいか（CMP-261216-0922 AC-24）。
 * 画面ごとに1回だけ権限を取得し、投稿カードへ真偽値で渡す（カードごとに取得しない）。
 *
 * BE の資格に合わせる:
 * - 新規投稿: MEMBER 以上（SUPPORTER・GUEST は不可）
 * - 返信・リアクション: 投稿が見える者のうち GUEST 以外。組織は配下配信で届いた直接所属の無い者（roleName=null）も可
 * - 他人の投稿の削除・ピン留め: ADMIN、MANAGE_POSTS を持つ DEPUTY_ADMIN
 *
 * 取得前・取得失敗はすべて false。
 */
export function useTimelineScopeCapabilities(scopeType: 'team' | 'organization', slug: Ref<string>) {
  const access = useRoleAccess(scopeType, slug)
  const { showError } = useNotification()
  const { t } = useI18n()

  const resolved = computed(() => access.roleResolved.value && !access.roleLoadFailed.value)
  const canPost = computed(() => resolved.value
    && (access.canManageScope.value || access.roleName.value === 'MEMBER'))
  const canModerate = computed(() => resolved.value
    && (access.isScopeAdmin.value || (access.canManageScope.value && access.can('MANAGE_POSTS'))))
  const canInteract = computed(() => resolved.value && access.roleName.value !== 'GUEST'
    && (scopeType === 'organization' || access.roleName.value !== null))

  watch(access.roleLoadFailed, (failed) => {
    if (failed) showError(t('timeline.permissionLoadFailed'))
  })

  /** 権限を取り直す。権限を外されたあと（操作の拒否・手動更新）に入口を残さないために呼ぶ。 */
  async function reload() {
    if (slug.value) await access.loadPermissions()
  }

  return { resolved, canPost, canModerate, canInteract, reload }
}
