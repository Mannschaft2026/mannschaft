import type { OAuthProviderResponse, UserLineStatusResponse } from '~/types/user-settings'

export function useAccountLinkedAccounts() {
  const notification = useNotification()
  const { t } = useI18n()
  const { getOAuthProviders, unlinkOAuthProvider, getLineStatus, unlinkLine, getOAuthLinkAuthUrl } =
    useUserSettingsApi()

  // LINE 連携は範囲外（先行リリース A4-5 T4）。閉鎖・未取得・取得失敗では LINE の状態取得・解除を呼ばない（fail-closed）。
  // OAuth（Google 等）は範囲内なので、LINE とは独立に取得し、LINE の失敗・閉鎖に巻き込まれない。
  const scopeOpen = useExtendedScopeOpen()

  const oauthProviders = ref<OAuthProviderResponse[]>([])
  const lineStatus = ref<UserLineStatusResponse | null>(null)
  // 閉鎖→開放などで世代が進んだら、古い取得の結果を捨てる
  let lineGeneration = 0

  async function loadOAuth() {
    try {
      const res = await getOAuthProviders()
      oauthProviders.value = res.data
    } catch {
      notification.error(t('settings.linked_accounts.toast.load_error'))
    }
  }

  async function loadLine() {
    if (!scopeOpen.value) {
      lineStatus.value = null
      return
    }
    const generation = ++lineGeneration
    try {
      const res = await getLineStatus()
      if (generation === lineGeneration && scopeOpen.value) lineStatus.value = res.data
    } catch {
      if (generation === lineGeneration) notification.error(t('settings.linked_accounts.toast.line_load_error'))
    }
  }

  async function loadLinkedAccounts() {
    await Promise.all([loadOAuth(), loadLine()])
  }

  // 閉鎖状態が後から確定したとき（未取得→開／開→閉）に追従する
  watch(scopeOpen, (open) => {
    if (open) {
      void loadLine()
    } else {
      lineGeneration++
      lineStatus.value = null
    }
  })

  async function handleUnlinkOAuth(provider: string) {
    try {
      await unlinkOAuthProvider(provider)
      oauthProviders.value = oauthProviders.value.filter((p) => p.provider !== provider)
      notification.success(t('settings.linked_accounts.toast.unlink_success', { provider: providerLabel(provider) }))
    } catch {
      notification.error(t('settings.linked_accounts.toast.unlink_error'))
    }
  }

  async function handleUnlinkLine() {
    if (!scopeOpen.value) return
    try {
      await unlinkLine()
      if (lineStatus.value) {
        lineStatus.value = {
          ...lineStatus.value,
          isLinked: false,
          lineUserId: null,
          displayName: null,
          pictureUrl: null,
        }
      }
      notification.success(t('settings.linked_accounts.toast.line_unlink_success'))
    } catch {
      notification.error(t('settings.linked_accounts.toast.line_unlink_error'))
    }
  }

  function providerLabel(provider: string) {
    return (
      (
        {
          google: 'Google',
          apple: 'Apple',
          github: 'GitHub',
          microsoft: 'Microsoft',
          line: 'LINE',
        } as Record<string, string>
      )[provider.toLowerCase()] || provider
    )
  }

  async function handleLinkOAuth(provider: string) {
    try {
      const res = await getOAuthLinkAuthUrl(provider)
      window.location.href = res.data.authUrl
    } catch {
      notification.error(t('settings.linked_accounts.toast.link_error'))
    }
  }

  function providerIcon(provider: string) {
    return (
      (
        {
          google: 'pi pi-google',
          apple: 'pi pi-apple',
          github: 'pi pi-github',
          microsoft: 'pi pi-microsoft',
        } as Record<string, string>
      )[provider.toLowerCase()] || 'pi pi-link'
    )
  }

  return {
    oauthProviders,
    lineStatus,
    loadLinkedAccounts,
    handleUnlinkOAuth,
    handleUnlinkLine,
    handleLinkOAuth,
    providerLabel,
    providerIcon,
  }
}
