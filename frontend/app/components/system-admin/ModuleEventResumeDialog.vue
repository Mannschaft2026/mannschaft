<script setup lang="ts">
import { z } from 'zod'
import { useForm } from 'vee-validate'
import { toTypedSchema } from '~/utils/toTypedSchema'

const props = defineProps<{
  publicationId: string
  busy: boolean
  checking: boolean
  failure: string | null
  requiresRecheck: boolean
  available: boolean
}>()
const emit = defineEmits<{ cancel: []; resume: [reason: string]; recheck: [] }>()
const { t } = useI18n()
const schema = computed(() => toTypedSchema(z.object({
  reason: z.string().trim().min(1, t('moduleEvents.reasonRequired')).max(500, t('moduleEvents.reasonMax')),
})))
const { defineField, handleSubmit, errors } = useForm({
  validationSchema: schema,
  initialValues: { reason: '' },
})
const [reason, reasonAttrs] = defineField('reason')
const submit = handleSubmit(({ reason: trimmedReason }) => {
  if (props.busy || props.checking || props.requiresRecheck || !props.available) return
  emit('resume', trimmedReason)
})
const blocked = computed(() => props.busy || props.checking)
</script>

<template>
  <Dialog
    :visible="true"
    modal
    :header="t('moduleEvents.resumeTitle')"
    :closable="!blocked"
    :close-on-escape="!blocked"
    :draggable="false"
    class="mx-3 w-full max-w-lg"
    @update:visible="(visible: boolean) => { if (!visible && !blocked) emit('cancel') }"
  >
    <form class="min-w-0 space-y-4" data-testid="module-event-resume-form" @submit.prevent="submit">
      <div class="min-w-0">
        <p class="font-semibold">{{ t('moduleEvents.publicationId') }}</p>
        <p class="break-all font-mono text-sm" data-testid="resume-publication-id">{{ publicationId }}</p>
      </div>
      <Message severity="warn" :closable="false">{{ t('moduleEvents.safety') }}</Message>
      <p class="text-sm">{{ t('moduleEvents.privateReason') }}</p>
      <div class="space-y-1">
        <label for="module-event-reason" class="block font-medium">{{ t('moduleEvents.reason') }}</label>
        <Textarea
          id="module-event-reason"
          v-model="reason"
          v-bind="reasonAttrs"
          :disabled="blocked"
          :invalid="!!errors.reason"
          :aria-invalid="!!errors.reason"
          aria-describedby="module-event-reason-hint module-event-reason-error"
          rows="5"
          class="w-full text-base"
          data-testid="module-event-reason"
        />
        <p id="module-event-reason-hint" class="text-sm text-surface-500">{{ t('moduleEvents.reasonHint') }}</p>
        <p id="module-event-reason-error" class="text-sm text-red-600" role="alert">{{ errors.reason }}</p>
      </div>
      <Message v-if="failure" severity="error" :closable="false" data-testid="module-event-resume-error">
        {{ failure }}
      </Message>
      <p v-if="failure && !available && !requiresRecheck" role="status">{{ t('moduleEvents.noLongerListed') }}</p>
      <Button
        v-if="failure"
        type="button"
        :label="t('moduleEvents.recheck')"
        icon="pi pi-refresh"
        severity="secondary"
        :loading="checking"
        :disabled="blocked"
        data-testid="module-event-recheck"
        @click="emit('recheck')"
      />
      <div class="flex flex-wrap justify-end gap-2">
        <Button type="button" :label="t('moduleEvents.cancel')" severity="secondary" :disabled="blocked" data-testid="module-event-cancel" @click="emit('cancel')" />
        <Button type="submit" :label="t('moduleEvents.resume')" severity="warn" :loading="busy" :disabled="blocked || requiresRecheck || !available" data-testid="module-event-submit" />
      </div>
    </form>
  </Dialog>
</template>
