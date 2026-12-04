import { onScopeDispose, ref } from 'vue'

/** 再送の連打ガード（BE のメールアドレス単位クールダウン 60 秒と揃える）。 */
const COOLDOWN_SECONDS = 60

/**
 * 確認メールの再送（登録直後・期限切れリンク・ログイン画面の未確認 AUTH_002 で共通）。
 *
 * 成功文言は「登録済みで未確認なら送信した」という中立の文言にする。BE はメールアドレスの
 * 存在有無で応答を変えない（列挙対策）ため、画面側でも区別できる出し方をしない。
 */
export function useResendVerificationEmail() {
  const { resendVerificationEmail } = useAuthApi()
  const notification = useNotification()
  const { t } = useI18n()

  const resending = ref(false)
  const cooldownSeconds = ref(0)
  let timer: ReturnType<typeof setInterval> | null = null

  function startCooldown() {
    cooldownSeconds.value = COOLDOWN_SECONDS
    if (timer) clearInterval(timer)
    timer = setInterval(() => {
      cooldownSeconds.value = Math.max(0, cooldownSeconds.value - 1)
      if (cooldownSeconds.value === 0 && timer) {
        clearInterval(timer)
        timer = null
      }
    }, 1000)
  }

  onScopeDispose(() => {
    if (timer) clearInterval(timer)
  })

  async function resend(email: string): Promise<void> {
    const address = email.trim()
    if (!address || resending.value || cooldownSeconds.value > 0) return
    resending.value = true
    try {
      await resendVerificationEmail(address)
      notification.success(t('auth.verify_email.resend_success'))
      startCooldown()
    }
    catch (err) {
      const e = (err as { data?: { error?: { code?: unknown, message?: unknown } } } | null)?.data?.error
      const message = typeof e?.message === 'string' && e.message ? e.message : undefined
      notification.error(
        t('auth.verify_email.resend_failed_title'),
        message || t('auth.verify_email.resend_failed_message'),
      )
      // BE のレート制限（AUTH_006 クールダウン / AUTH_044 集中）なら、すぐ再試行させない
      if (e?.code === 'AUTH_006' || e?.code === 'AUTH_044') startCooldown()
    }
    finally {
      resending.value = false
    }
  }

  return { resend, resending, cooldownSeconds }
}
