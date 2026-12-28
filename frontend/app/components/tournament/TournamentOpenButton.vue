<script setup lang="ts">
import type { TournamentResponse } from '~/types/tournament'

const props = defineProps<{
  orgId: string
  tournamentId: number
  tournament: TournamentResponse
  roleResolved: boolean
  canManageScope: boolean
}>()
const emit = defineEmits<{ updated: [tournament: TournamentResponse] }>()
const { t } = useI18n()
const { updateTournamentStatus } = useTournamentApi()
const notification = useNotification()
const visible = ref(false)
const saving = ref(false)
const canOpen = computed(() => props.roleResolved && props.canManageScope && props.tournament.structure?.status === 'DRAFT')

let contextVersion = 0
watch(() => [props.orgId, props.tournamentId, props.tournament.id], () => {
  visible.value = false
}, { flush: 'sync' })
watch(() => [props.roleResolved, props.canManageScope, props.tournament, props.tournament.id, props.tournament.structure?.status, props.orgId, props.tournamentId], () => {
  contextVersion++
  if (!canOpen.value) visible.value = false
}, { flush: 'sync' })

async function confirmOpen() {
  if (saving.value || !canOpen.value) return
  const requestVersion = contextVersion
  const original = props.tournament
  const orgId = props.orgId
  const tournamentId = props.tournamentId
  saving.value = true
  try {
    const { data } = await updateTournamentStatus(orgId, tournamentId, { status: 'OPEN' })
    if (requestVersion !== contextVersion || !canOpen.value || props.tournament !== original || props.orgId !== orgId || props.tournamentId !== tournamentId) return
    emit('updated', data)
    visible.value = false
    notification.success(t('common.resume.saved'))
  } catch {
    if (requestVersion === contextVersion) notification.error(t('common.resume.saveError'))
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <button v-if="canOpen" type="button" class="rounded border border-primary-400 px-2 py-0.5 text-xs text-primary" data-testid="tournament-open" @click="visible = true">
    {{ t('tournament.status.DRAFT') }} → {{ t('tournament.status.OPEN') }}
  </button>
  <Dialog v-model:visible="visible" modal :header="t('button.confirm')" :closable="!saving" :close-on-escape="!saving">
    <p>{{ t('tournament.status.DRAFT') }} → {{ t('tournament.status.OPEN') }}</p>
    <template #footer>
      <Button type="button" :label="t('common.cancel')" text :disabled="saving" data-testid="tournament-open-cancel" @click="visible = false" />
      <Button type="button" :label="t('button.confirm')" :disabled="saving || !canOpen" :loading="saving" data-testid="tournament-open-confirm" @click="confirmOpen" />
    </template>
  </Dialog>
</template>
