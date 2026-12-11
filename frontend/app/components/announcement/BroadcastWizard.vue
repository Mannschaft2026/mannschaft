<script setup lang="ts">
import type { AnnouncementScopeType } from '~/types/announcement'
import type {
  BroadcastRequest,
  BroadcastResponse,
  WizardFormState,
  WizardStep,
  BulletinThreadContent,
  TimelinePostContent,
  BlogPostContent,
  TodoContent,
  ScheduleContent,
  SurveyContent,
} from '~/types/announcement_broadcast'
import { buildAudienceFields } from '~/utils/broadcastAudience'

const props = defineProps<{
  visible: boolean
  scopeType: AnnouncementScopeType
  scopeId: string
  isAdmin?: boolean
  /** ブログ記事チャネルを出すか（スコープ管理者だけ。CMP-261207-0832）。 */
  canPostBlog?: boolean
}>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
  success: [result: BroadcastResponse]
}>()

const { t } = useI18n()
const notification = useNotification()
const { broadcast, broadcasting, broadcastError } = useAnnouncementBroadcast(props.scopeType, props.scopeId)

const currentStep = ref<WizardStep>(1)
const contentStep = ref<{ validateDates?: () => boolean; hasInvalidDateInput?: () => boolean } | null>(null)

/** 使い方モーダルの表示状態 */
const showHelp = ref(false)

const initialFormState: WizardFormState = {
  step: 1,
  targetRole: 'MEMBERS_AND_ABOVE',
  targetMode: 'ALL',
  targetTeamIds: null,
  targetGroupIds: [],
  targetGroupRange: null,
  includeUnassigned: false,
  templateEmptied: false,
  selectedChannel: null,
  templateId: null,
  priority: 'NORMAL',
  expiresAt: null,
  content: {},
}

const formState = ref<WizardFormState>({ ...initialFormState })

/**
 * 送信結果（宛先を絞った告知のときだけ保持する）。
 * 「宛先: …（送信時 N チーム）」と表示判定の注記を見せるため、送信後すぐには閉じない（F01.2.1 §8.2・AC-H17）。
 */
const sentResult = ref<BroadcastResponse | null>(null)

/** 何かしら入力されているかどうかの判定 */
const isDirty = computed(() => {
  if (sentResult.value) return false
  const c = formState.value.content as Record<string, unknown>
  const hasTitle = typeof c.title === 'string' && c.title.trim().length > 0
  const hasBody = typeof c.body === 'string' && c.body.trim().length > 0
  return hasTitle || hasBody || formState.value.selectedChannel !== null
})

const stepTitle = computed(() => {
  if (sentResult.value) return t('announcement.broadcast_done_title')
  const stepLabels: Record<WizardStep, string> = {
    1: t('announcement.step1_title'),
    2: t('announcement.step2_title'),
    3: t('announcement.step3_title'),
  }
  const stepNum = t('announcement.step_of', { current: currentStep.value, total: 3 })
  return `${t('announcement.wizard_title')} — ${stepNum} ${stepLabels[currentStep.value]}`
})

function resetWizard() {
  showHelp.value = false
  sentResult.value = null
  currentStep.value = 1
  formState.value = { ...initialFormState }
}

function handleClose() {
  if (isDirty.value) {
    // 入力があれば確認ダイアログを表示
    if (window.confirm(t('announcement.unsaved_changes_warning'))) {
      resetWizard()
      emit('update:visible', false)
    }
  } else {
    resetWizard()
    emit('update:visible', false)
  }
}

function onNext() {
  if (currentStep.value < 3) {
    currentStep.value = (currentStep.value + 1) as WizardStep
    formState.value = { ...formState.value, step: currentStep.value }
  }
}

function onBack() {
  if (currentStep.value === 3 && contentStep.value?.hasInvalidDateInput?.()) return
  if (currentStep.value > 1) {
    currentStep.value = (currentStep.value - 1) as WizardStep
    formState.value = { ...formState.value, step: currentStep.value }
  }
}

async function handleSubmit() {
  if (contentStep.value?.validateDates?.() === false) return
  const { selectedChannel, targetRole, templateId, priority, expiresAt, content } = formState.value
  if (!selectedChannel) return

  const request: BroadcastRequest = {
    channel: selectedChannel,
    targetRole,
    // 宛先: すべて / チームを選ぶ / チームグループで選ぶ（選んでいないモードの項目は送らない）
    ...buildAudienceFields(formState.value),
    templateId: templateId ?? null,
    priority,
    expiresAt: expiresAt ?? null,
    content: buildChannelContent(selectedChannel, content),
  }

  try {
    const result = await broadcast(request)
    notification.success(t('announcement.broadcast_success'))
    emit('success', result)
    if ((result.warnings ?? []).some(w => w.startsWith('TEMPLATE_GROUPS_REMOVED'))) {
      notification.warn(t('announcement.template_deleted_groups_removed'))
    }
    if (result.targetAudience) {
      // 宛先を絞った告知: 送信時の宛先と注記を見せてから閉じる
      sentResult.value = result
      return
    }
    resetWizard()
    emit('update:visible', false)
  } catch {
    // BE の真因は broadcastError に格納済み。握り潰さずユーザーへ提示する。
    notification.error(broadcastError.value ?? t('announcement.broadcast_error_generic'))
  }
}

/**
 * チャネルに応じたコンテンツオブジェクトを構築する。
 *
 * <p>各チャネルが必要とするフィールドを **欠落なく** 引き継ぐ（pass-through）。
 * SCHEDULE の startAt/allDay/location 等、SURVEY の closesAt 等を捨てると
 * BE 側で必須フィールド欠落・締切未設定になるため、すべて転送する。
 * キー名は BE（camelCase）が読むものに合わせる。</p>
 */
function buildChannelContent(
  channel: NonNullable<WizardFormState['selectedChannel']>,
  content: WizardFormState['content'],
): BroadcastRequest['content'] {
  const c = content as Record<string, unknown>
  const str = (v: unknown): string => (typeof v === 'string' ? v : '')
  const strOrNull = (v: unknown): string | null => (typeof v === 'string' && v.length > 0 ? v : null)

  if (channel === 'TIMELINE_POST') {
    // BE のタイムラインアダプターは body を読む。Step3 の入力（body）をそのまま送る。
    return { body: str(c.body ?? c.content) } as TimelinePostContent
  }
  if (channel === 'BULLETIN_THREAD') {
    return {
      title: str(c.title),
      body: str(c.body),
      categoryId: typeof c.categoryId === 'number' ? c.categoryId : undefined,
    } as BulletinThreadContent
  }
  if (channel === 'BLOG_POST') {
    return { title: str(c.title), body: str(c.body) } as BlogPostContent
  }
  if (channel === 'TODO') {
    return { title: str(c.title), body: str(c.body) } as TodoContent
  }
  if (channel === 'SCHEDULE') {
    return {
      title: str(c.title),
      startAt: strOrNull(c.startAt),
      endAt: strOrNull(c.endAt),
      allDay: c.allDay === true,
      description: strOrNull(c.description),
      location: strOrNull(c.location),
    } as ScheduleContent
  }
  // SURVEY
  return {
    title: str(c.title),
    description: strOrNull(c.description),
    closesAt: strOrNull(c.closesAt),
  } as SurveyContent
}

// visible が false になった際にウィザードをリセット
watch(
  () => props.visible,
  (val) => {
    if (!val) resetWizard()
  },
)
</script>

<template>
  <Dialog
    :visible="visible"
    :header="stepTitle"
    :modal="true"
    :closable="true"
    :close-on-escape="!showHelp"
    :style="{ width: '560px', maxWidth: '95vw' }"
    :draggable="false"
    @update:visible="handleClose"
  >
    <div class="py-2">
      <!-- 使い方モーダルを開く（全ステップ共通） -->
      <div class="mb-2 flex justify-end">
        <Button
          :label="$t('announcement.broadcast_guide.toggle')"
          icon="pi pi-question-circle"
          text
          size="small"
          class="min-h-11 min-w-11"
          aria-haspopup="dialog"
          data-testid="broadcast-guide-toggle"
          @click="showHelp = true"
        />
      </div>

      <!-- 送信完了（宛先を絞った告知のみ）: 送信履歴と同じ「宛先: …（送信時 N チーム）」を見せる -->
      <div
        v-if="sentResult"
        class="flex flex-col gap-4"
        data-testid="broadcast-sent-panel"
      >
        <BroadcastAudienceSummary :audience="sentResult.targetAudience" />
        <div class="flex justify-end">
          <Button
            :label="$t('button.close')"
            icon="pi pi-check"
            data-testid="broadcast-sent-close"
            @click="handleClose"
          />
        </div>
      </div>

      <BroadcastStep1Audience
        v-else-if="currentStep === 1"
        v-model="formState"
        :scope-type="scopeType"
        :scope-id="scopeId"
        :is-admin="isAdmin"
        @next="onNext"
      />
      <BroadcastStep2Channel
        v-else-if="currentStep === 2"
        v-model="formState"
        :can-post-blog="canPostBlog"
        @back="onBack"
        @next="onNext"
      />
      <BroadcastStep3Content
        v-else
        ref="contentStep"
        v-model="formState"
        :scope-type="scopeType"
        :scope-id="scopeId"
        :broadcasting="broadcasting"
        :is-admin="isAdmin"
        @back="onBack"
        @submit="handleSubmit"
      />
    </div>
  </Dialog>
  <BroadcastGuideModal v-model:visible="showHelp" />
</template>
