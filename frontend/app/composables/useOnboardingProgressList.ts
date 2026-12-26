import type { Ref } from 'vue'
import type { OnboardingProgressStatus, OnboardingProgressSummary } from '~/types/onboarding'

const PAGE_SIZE = 20

/** 管理者の進捗一覧（サーバー側のページ送りと状態の絞り込み）。チーム・組織の管理画面で使う。 */
export function useOnboardingProgressList(scopeType: 'team' | 'organization', scopeId: Ref<string>) {
  const { t } = useI18n()
  const notification = useNotification()
  const onboardingApi = useOnboardingApi()

  const progresses = ref<OnboardingProgressSummary[]>([])
  const total = ref(0)
  const page = ref(0)
  const status = ref<OnboardingProgressStatus | 'ALL'>('ALL')
  const loading = ref(false)
  let latest = 0

  /** 現在の条件で読み込む。後発の読み込みがあれば、この回の結果（失敗を含む）は捨てる。 */
  async function load() {
    const request = ++latest
    loading.value = true
    try {
      const res = await onboardingApi.listProgresses(scopeType, scopeId.value, {
        ...(status.value === 'ALL' ? {} : { status: status.value }),
        page: page.value,
        size: PAGE_SIZE,
      })
      if (request !== latest) return
      progresses.value = res.data
      total.value = res.meta.total
    } catch (e) {
      if (request === latest) throw e
    } finally {
      if (request === latest) loading.value = false
    }
  }

  async function reload() {
    try {
      await load()
    } catch {
      // 前の条件の行を新しい条件の結果に見せない
      progresses.value = []
      notification.error(t('onboarding.load_failed'))
    }
  }

  function changePage(next: number) {
    page.value = next
    return reload()
  }

  function changeStatus(next: OnboardingProgressStatus | 'ALL') {
    status.value = next
    page.value = 0
    return reload()
  }

  return { progresses, total, page, status, loading, load, changePage, changeStatus }
}
