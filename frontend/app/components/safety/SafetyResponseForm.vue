<script setup lang="ts">
import type { SafetyCheck, SafetyResponseStatus } from '~/types/safety'
import { isSafetyResponseStatus, SAFETY_RESPONSE_STATUSES, safetyStatusSeverity } from '~/utils/safetyCheck'

/** 閲覧者本人の回答欄。未回答なら回答フォーム、回答済みなら自分の回答、終了・対象外なら案内を出す。 */
const props = defineProps<{
  check: SafetyCheck
  /** 回答の対象者か（GUEST は対象外）。 */
  canRespond: boolean
}>()

const emit = defineEmits<{
  /** 回答した、または他の端末・管理者の操作で状態が変わっていた。親は最新の状態を取り直す。 */
  changed: []
}>()

const safetyApi = useSafetyCheckApi()
const notification = useNotification()
const { notifyFailure } = useSafetyCheckFailure()
const { formatDateTime } = useDatetime()
const { t } = useI18n()

const status = ref<SafetyResponseStatus | null>(null)
const message = ref('')
const statusMissing = ref(false)
const submitting = ref(false)

const mine = computed(() => props.check.myResponse ?? null)

async function submit() {
  statusMissing.value = status.value === null
  if (status.value === null || submitting.value) return
  submitting.value = true
  try {
    await safetyApi.respondToSafetyCheck(props.check.id, {
      status: status.value,
      message: message.value.trim() || undefined,
    })
    notification.success(t('safetyCheck.respond.submitted'))
    emit('changed')
  } catch (error) {
    if (notifyFailure(error, 'safetyCheck.respond.failed')) emit('changed')
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <section class="rounded-lg border border-surface-300 p-4 dark:border-surface-600">
    <h3 class="mb-2 text-sm font-semibold">{{ $t('safetyCheck.respond.title') }}</h3>

    <div v-if="mine" class="space-y-2" data-testid="safety-my-response">
      <div class="flex flex-wrap items-center gap-2">
        <Tag
          :value="isSafetyResponseStatus(mine.status) ? $t(`safetyCheck.response.${mine.status}`) : mine.status"
          :severity="safetyStatusSeverity(mine.status)"
          rounded
        />
        <span class="text-xs text-surface-500">{{ formatDateTime(mine.respondedAt) }}</span>
      </div>
      <p v-if="mine.message" class="whitespace-pre-wrap break-words text-sm">{{ mine.message }}</p>
    </div>

    <p v-else-if="!canRespond" class="text-sm text-surface-500" data-testid="safety-respond-not-target">
      {{ $t('safetyCheck.respond.not_target') }}
    </p>

    <p v-else-if="check.status !== 'ACTIVE'" class="text-sm text-surface-500" data-testid="safety-respond-closed">
      {{ $t('safetyCheck.respond.closed') }}
    </p>

    <form v-else class="space-y-3" @submit.prevent="submit">
      <fieldset :aria-describedby="statusMissing ? 'safety-respond-status-error' : undefined">
        <legend class="mb-2 text-sm">{{ $t('safetyCheck.respond.prompt') }}</legend>
        <div class="grid grid-cols-1 gap-2 sm:grid-cols-3">
          <label
            v-for="option in SAFETY_RESPONSE_STATUSES"
            :key="option"
            class="flex min-h-11 cursor-pointer items-center gap-2 rounded-lg border p-3 text-sm font-medium focus-within:ring-2 focus-within:ring-primary"
            :class="status === option ? 'border-primary bg-primary/5' : 'border-surface-300 dark:border-surface-600'"
          >
            <input
              v-model="status"
              type="radio"
              name="safety-respond-status"
              :value="option"
              :data-testid="`safety-respond-${option}`"
              @change="statusMissing = false"
            >
            {{ $t(`safetyCheck.response.${option}`) }}
          </label>
        </div>
      </fieldset>
      <small
        v-if="statusMissing"
        id="safety-respond-status-error"
        class="block text-red-600 dark:text-red-400"
        role="alert"
        data-testid="safety-respond-status-error"
      >{{ $t('safetyCheck.respond.status_required') }}</small>
      <div>
        <label for="safety-respond-message" class="mb-1 block text-sm">{{ $t('safetyCheck.respond.message') }}</label>
        <Textarea
          id="safety-respond-message"
          v-model="message"
          rows="2"
          maxlength="200"
          class="w-full"
          data-testid="safety-respond-message"
        />
      </div>
      <Button
        type="submit"
        :label="$t('safetyCheck.respond.submit')"
        icon="pi pi-send"
        :loading="submitting"
        data-testid="safety-respond-submit"
      />
    </form>
  </section>
</template>
