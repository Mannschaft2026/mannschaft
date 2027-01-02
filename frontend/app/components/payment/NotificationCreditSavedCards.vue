<script setup lang="ts">
import StripeOperationNotice from '~/components/payment/StripeOperationNotice.vue'
import { useStripeOperationNotice } from '~/composables/useStripeOperationNotice'
import Button from 'primevue/button'
import type {
  NotificationCreditCardAttestation, NotificationCreditCardOwnership, NotificationCreditSavedCard,
} from '~/types/notification-credit'

const props = defineProps<{
  orgId: string
  cards: NotificationCreditSavedCard[]
  returningSetupId: string | null
  registrationEnabled: boolean
}>()
const emit = defineEmits<{ changed: [] }>()
const { t } = useI18n()
const { run: runStripeOperation } = useStripeOperationNotice()
const route = useRoute()
const api = useNotificationCreditApi()
const { mountPaymentElement, confirmSetup } = useStripeSetup()
const busy = ref(false)
const message = ref('')
const registered = ref(false)
const adding = ref(false)
const ownership = ref<NotificationCreditCardOwnership>('MANAGER')
const consent = ref(false)
const setupId = ref<string | null>(null)
const setupAccepted = ref(false)
const confirming = ref<string | null>(null)
const removing = ref<string | null>(null)
const elementHost = 'notification-credit-setup-element'
type AttestationFlag = Exclude<keyof NotificationCreditCardAttestation, 'evidence'>
const attestations: { field: AttestationFlag; label: string }[] = [
  { field: 'delegated', label: 'notificationCredit.cardDelegated' },
  { field: 'uniquelyMatched', label: 'notificationCredit.cardUniquelyMatched' },
  { field: 'organizationContractHolder', label: 'notificationCredit.cardOrganizationHolder' },
  { field: 'noIndividualRestriction', label: 'notificationCredit.cardNoIndividualRestriction' },
  { field: 'successorUseApproved', label: 'notificationCredit.cardSuccessorApproved' },
]
const evidence = ref<NotificationCreditCardAttestation['evidence']>('CONTRACT')
const checked = ref<AttestationFlag[]>([])
let mounted = true
let element: Awaited<ReturnType<typeof mountPaymentElement>> | null = null

function clearRegistration() {
  element?.unmount()
  element = null
  adding.value = false
  setupId.value = null
  setupAccepted.value = false
  consent.value = false
}

onBeforeUnmount(() => {
  mounted = false
  clearRegistration()
})

function resetFeedback() {
  message.value = ''
  registered.value = false
}

async function prepareRegistration() {
  if (!props.registrationEnabled || !consent.value || busy.value) return
  busy.value = true
  resetFeedback()
  try {
    const { data } = await runStripeOperation(() => api.setupSavedCard(props.orgId, ownership.value))
    if (!mounted) return
    setupId.value = data.setupId
    await nextTick()
    if (!mounted) return
    const instance = await mountPaymentElement(data.clientSecret, elementHost)
    if (mounted) element = instance
    else instance.unmount()
  } catch {
    setupId.value = null
    message.value = t('notificationCredit.savedCardOperationFailed')
  } finally {
    busy.value = false
  }
}

async function completeRegistration(id: string) {
  await runStripeOperation(() => api.completeSavedCard(props.orgId, id))
  if (!mounted) return
  clearRegistration()
  registered.value = true
  emit('changed')
}

async function saveRegistration() {
  const id = setupId.value
  if (!props.registrationEnabled || busy.value || !id) return
  busy.value = true
  resetFeedback()
  try {
    if (!setupAccepted.value) {
      if (!element) return
      const returnUrl = new URL(route.path, window.location.origin)
      returnUrl.searchParams.set('savedCardSetup', id)
      const result = await confirmSetup({ ...element, returnUrl: returnUrl.href })
      if (!mounted) return
      if (result.status === 'error') {
        message.value = result.message
        return
      }
      setupAccepted.value = true
    }
    await completeRegistration(id)
  } catch {
    message.value = t('notificationCredit.savedCardOperationFailed')
  } finally {
    busy.value = false
  }
}

onMounted(async () => {
  const id = props.returningSetupId
  if (!id || !props.registrationEnabled) return
  adding.value = true
  setupId.value = id
  setupAccepted.value = true
  await saveRegistration()
})

function requestConfirm(cardId: string) {
  resetFeedback()
  confirming.value = cardId
  removing.value = null
  checked.value = []
  evidence.value = 'CONTRACT'
}

async function confirmCard(cardId: string) {
  if (busy.value || checked.value.length !== attestations.length) return
  busy.value = true
  resetFeedback()
  try {
    const body: NotificationCreditCardAttestation = {
      evidence: evidence.value,
      delegated: checked.value.includes('delegated'),
      uniquelyMatched: checked.value.includes('uniquelyMatched'),
      organizationContractHolder: checked.value.includes('organizationContractHolder'),
      noIndividualRestriction: checked.value.includes('noIndividualRestriction'),
      successorUseApproved: checked.value.includes('successorUseApproved'),
    }
    await api.confirmOrganizationCard(props.orgId, cardId, body)
    if (mounted) {
      confirming.value = null
      emit('changed')
    }
  } catch {
    message.value = t('notificationCredit.savedCardOperationFailed')
  } finally {
    busy.value = false
  }
}

async function removeCard(cardId: string) {
  if (busy.value) return
  if (removing.value !== cardId) {
    confirming.value = null
    removing.value = cardId
    return
  }
  busy.value = true
  resetFeedback()
  try {
    await runStripeOperation(() => api.removeSavedCard(props.orgId, cardId))
    if (mounted) {
      removing.value = null
      emit('changed')
    }
  } catch {
    message.value = t('notificationCredit.savedCardOperationFailed')
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <section class="bg-white dark:bg-gray-900 rounded-xl shadow p-6 space-y-4">
    <h2 class="text-lg font-semibold">{{ t('notificationCredit.savedCards') }}</h2>
    <p v-if="message" role="alert" class="text-sm text-red-600">{{ message }}</p>
    <p v-if="registered" role="status">{{ t('notificationCredit.cardRegistered') }}</p>
    <ul v-if="cards.length" class="space-y-3">
      <li v-for="card in cards" :key="card.id" class="space-y-3 border-b pb-3">
        <div class="flex flex-wrap items-center gap-3">
          <span v-if="card.available">{{ t('notificationCredit.maskedCard', { brand: card.brand ?? '', last4: card.last4 ?? '' }) }}</span>
          <span v-else>{{ t('notificationCredit.cardUnavailable') }}</span>
          <span>{{ t(card.ownership === 'ORGANIZATION' ? 'notificationCredit.organizationCard' : 'notificationCredit.managerCard') }}</span>
          <span v-if="card.state === 'PENDING'">{{ t('notificationCredit.cardPending') }}</span>
          <Button v-if="card.available && card.ownership === 'ORGANIZATION' && card.state === 'PENDING'" type="button" data-testid="credit-verify-organization-card" severity="secondary" outlined :disabled="busy" @click="requestConfirm(card.id)">
            {{ t('notificationCredit.verifyOrganizationCard') }}
          </Button>
          <Button v-if="removing !== card.id" type="button" severity="secondary" outlined :disabled="busy" @click="removeCard(card.id)">
            {{ t('notificationCredit.removeCard') }}
          </Button>
        </div>
        <form v-if="confirming === card.id" class="space-y-3" @submit.prevent="confirmCard(card.id)">
          <p>{{ t('notificationCredit.cardEvidenceHelp') }}</p>
          <label class="flex flex-wrap items-center gap-2">
            {{ t('notificationCredit.cardEvidence') }}
            <select v-model="evidence" :disabled="busy" class="rounded border px-2 py-1">
              <option value="CONTRACT">{{ t('notificationCredit.cardContract') }}</option>
              <option value="PORTAL">{{ t('notificationCredit.cardPortal') }}</option>
            </select>
          </label>
          <label v-for="attestation in attestations" :key="attestation.field" class="flex items-start gap-2">
            <input v-model="checked" type="checkbox" :value="attestation.field" :disabled="busy" class="mt-1">
            {{ t(attestation.label) }}
          </label>
          <Button type="submit" :loading="busy" :disabled="checked.length !== attestations.length">{{ t('notificationCredit.verifyOrganizationCard') }}</Button>
          <Button type="button" severity="secondary" text :disabled="busy" @click="confirming = null">{{ t('notificationCredit.closeCardForm') }}</Button>
        </form>
        <div v-if="removing === card.id" class="space-y-2">
          <p>{{ t('notificationCredit.confirmRemoveCard') }}</p>
          <StripeOperationNotice phase="before" />
          <Button type="button" :loading="busy" @click="removeCard(card.id)">{{ t('notificationCredit.removeCard') }}</Button>
          <Button type="button" severity="secondary" text :disabled="busy" @click="removing = null">{{ t('payment.purchaseReauth.cancel') }}</Button>
        </div>
      </li>
    </ul>
    <Button v-if="registrationEnabled && !adding" type="button" data-testid="credit-register-card" @click="resetFeedback(); adding = true">{{ t('notificationCredit.registerCard') }}</Button>
    <form v-if="registrationEnabled && adding" class="space-y-3" @submit.prevent="setupId ? saveRegistration() : prepareRegistration()">
      <fieldset v-if="!setupId" class="space-y-2" :disabled="busy">
        <legend class="font-medium">{{ t('notificationCredit.registerCard') }}</legend>
        <label class="flex items-center gap-2">
          <input v-model="ownership" type="radio" name="notification-credit-card-ownership" value="MANAGER">
          {{ t('notificationCredit.managerCard') }}
        </label>
        <label class="flex items-center gap-2">
          <input v-model="ownership" type="radio" name="notification-credit-card-ownership" value="ORGANIZATION">
          {{ t('notificationCredit.organizationCard') }}
        </label>
        <label class="flex items-start gap-2">
          <input v-model="consent" type="checkbox" class="mt-1">
          {{ t('notificationCredit.cardConsent') }}
        </label>
      </fieldset>
      <div v-if="setupId && !setupAccepted" :id="elementHost" />
      <StripeOperationNotice phase="before" />
      <Button type="submit" data-testid="credit-register-submit" :loading="busy" :disabled="!consent && !setupId">
        {{ t(setupId ? 'notificationCredit.saveCard' : 'notificationCredit.enterCardDetails') }}
      </Button>
      <Button type="button" severity="secondary" text :disabled="busy" @click="clearRegistration">{{ t('notificationCredit.closeCardForm') }}</Button>
    </form>
  </section>
</template>
