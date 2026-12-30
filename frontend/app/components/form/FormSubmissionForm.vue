<script setup lang="ts">
import { onBeforeRouteUpdate } from 'vue-router'
import type {
  FormFieldResponse,
  FormSubmissionResponse,
  FormTemplateResponse,
  SubmissionStatus,
  SubmissionValueRequest,
} from '~/types/form'
import type { AnswerDraft } from '~/utils/formAnswer'
import {
  emptyAnswerDraft, isFieldAnswered, selectedOptions, toAnswerDraft, toDetachedValues, toMultiSelectValue, toValueRequest,
} from '~/utils/formAnswer'
import { parseOptionsJson } from '~/utils/formOptions'
import { focusFirstInvalid } from '~/utils/focusFirstInvalid'
import { getApiErrorCode, getLoadErrorHttpStatus } from '~/utils/loadError'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: number
  templateId: number
  submissionId?: number
  visible: boolean
}>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
  saved: []
}>()

/** 添付の制限。BE の presignUploadUrl と同じ（署名かどうかは項目の種類ではなく fieldKey で決まる）。 */
const ATTACHMENT_RULE = {
  maxBytes: 10 * 1024 * 1024,
  types: ['application/pdf', 'image/jpeg', 'image/png', 'image/gif', 'image/webp'],
  hint: 'forms.file.hint',
  tooLarge: 'forms.file.too_large',
  invalidType: 'forms.file.invalid_type',
}
const SIGNATURE_RULE: typeof ATTACHMENT_RULE = {
  maxBytes: 500 * 1024,
  types: ['image/png'],
  hint: 'forms.file.signature_hint',
  tooLarge: 'forms.file.signature_too_large',
  invalidType: 'forms.file.signature_invalid_type',
}
/**
 * 長い選択肢でも画面の幅に収め、折り返して全部読めるようにする。
 * 一覧の幅は欄の幅（PrimeVue が min-width で指定する）にそろえる。
 */
const WRAP = '!whitespace-normal [overflow-wrap:anywhere]'
const SELECT_WRAP = {
  root: { class: 'min-w-0' },
  label: { class: `min-w-0 ${WRAP}` },
  overlay: { class: '!w-0' },
  option: { class: WRAP },
}
const MULTI_SELECT_WRAP = {
  root: { class: 'min-w-0' },
  labelContainer: { class: 'min-w-0' },
  label: { class: `!flex-wrap ${WRAP}` },
  overlay: { class: '!w-0' },
  option: { class: `${WRAP} [&_.p-checkbox]:shrink-0` },
  optionLabel: { class: 'min-w-0' },
}
const fileRule = (fieldKey: string) => fieldKey.toLowerCase().includes('signature') ? SIGNATURE_RULE : ATTACHMENT_RULE

const formApi = useFormApi()
const notification = useNotification()
const { handleApiError } = useErrorHandler()
const errorReport = useErrorReport()
const { t } = useI18n()
const { formatDateTime } = useDatetime()
const idPrefix = useId()

const dateValidations = new Map<string, ReturnType<typeof useDatePickerManualValidation>>()
function dateValidation(key: string) {
  let validation = dateValidations.get(key)
  if (!validation) {
    validation = useDatePickerManualValidation('yy-mm-dd')
    dateValidations.set(key, validation)
  }
  return validation
}

const template = ref<FormTemplateResponse | null>(null)
const loading = ref(false)
const loadFailed = ref(false)
const loadError = shallowRef<unknown>(null)
const saving = ref(false)
const fieldErrors = ref<Record<string, string>>({})
const answers = ref<Record<string, AnswerDraft>>({})
/** 選んだがまだ保存できていない添付。保存に成功するまで answers の fileKey（元の添付）は変えない。 */
const pendingFiles = shallowRef<Record<string, File>>({})
/** 受け付けられないファイルを選んだ項目と理由。選び直すか「外す」まで保存させない（入力の検査では消えない）。 */
const rejectedFiles = ref<Record<string, string>>({})
/** この開き方で対象にしている提出。新規で下書きを作ったら覚えて、再試行で増やさない。 */
const draftId = ref<number | null>(null)
const status = ref<SubmissionStatus | null>(null)
/** 開いた時点で入力済みだった項目（提出済みの編集では、これを空にする変更だけを止める）。 */
let answeredAtOpen = new Set<string>()
/** 状態が食い違って、この画面からはもう保存できないときの案内（文言キー）。入力は残して見せる。 */
const notice = ref<string | null>(null)
/** 締切後・公開終了後でもサーバーに下書き・差戻しがあれば保存はできるので、提出だけを止める（値は案内の文言キー）。 */
const submitClosed = ref<string | null>(null)
/**
 * 下書きの新規作成が応答なしで終わった印。beforeId は作成を送る前の自分の最新の提出番号、sent はそのとき
 * 送った内容の写し。これより後の番号で内容も同じものだけを「直前の失敗でできたもの」とみなす
 * （番号だけでは、後から別の画面で作られた下書きと区別できない）。
 */
let lostCreate: { beforeId: number, sent: SubmissionValueRequest[] } | null = null
/** 未保存の変更を比べる基準を取り終えたか。 */
const baselineReady = ref(false)
const bodyRef = ref<HTMLElement | null>(null)
/** テンプレートから外れた項目の保存済み回答。PUT は回答を置き換えるので、そのまま送り返す。 */
let detachedValues: SubmissionValueRequest[] = []
/** 開き直し・切り替えのたびに進める。古い応答を画面へ反映しない。 */
let generation = 0

const fields = computed(() => template.value?.fields ?? [])
const isSubmittedEdit = computed(() => status.value !== null && status.value !== 'DRAFT' && status.value !== 'RETURNED')
/** 承認・却下の後は、編集の許可があっても直せない（提出後の編集は承認前だけ）。 */
const readOnly = computed(() => isSubmittedEdit.value
  && (status.value !== 'SUBMITTED' || !template.value?.editPolicy.allowEditAfterSubmit))
/** 保存中の入力は送信内容に入らないので、入力欄を止める。 */
const inputDisabled = computed(() => readOnly.value || saving.value)
const ready = computed(() => !loading.value && !loadFailed.value && template.value !== null)

function reset() {
  generation++
  template.value = null
  loading.value = false
  loadFailed.value = false
  loadError.value = null
  saving.value = false
  fieldErrors.value = {}
  answers.value = {}
  pendingFiles.value = {}
  rejectedFiles.value = {}
  draftId.value = null
  status.value = null
  answeredAtOpen = new Set()
  detachedValues = []
  dateValidations.clear()
  notice.value = null
  submitClosed.value = null
  lostCreate = null
  baselineReady.value = false
}

async function load() {
  const current = ++generation
  loading.value = true
  loadFailed.value = false
  try {
    const [templateRes, submissionRes] = await Promise.all([
      formApi.getTemplate(props.scopeType, props.scopeId, props.templateId),
      props.submissionId
        ? formApi.getSubmission(props.scopeType, props.scopeId, props.submissionId)
        : null,
    ])
    if (current !== generation) return
    const saved: FormSubmissionResponse | null = submissionRes?.data ?? null
    const values = saved?.values ?? []
    const next: Record<string, AnswerDraft> = {}
    for (const field of templateRes.data.fields) {
      next[field.fieldKey] = toAnswerDraft(values.find(v => v.fieldKey === field.fieldKey))
    }
    answers.value = next
    answeredAtOpen = new Set(templateRes.data.fields
      .filter(field => isFieldAnswered(field.fieldType, next[field.fieldKey]!))
      .map(field => field.fieldKey))
    detachedValues = toDetachedValues(values, new Set(templateRes.data.fields.map(field => field.fieldKey)))
    draftId.value = saved?.id ?? null
    status.value = saved?.status ?? null
    template.value = templateRes.data
    guard.resetBaseline()
    baselineReady.value = true
  } catch (error) {
    if (current !== generation) return
    loadError.value = error
    loadFailed.value = true
    notification.error(t('forms.load_template_failed'))
  } finally {
    if (current === generation) loading.value = false
  }
}

/** 利用者が入力した内容（送る形にそろえて比べる）。 */
const inputSnapshot = computed(() => [
  fields.value.map(field => toValueRequest(field, answer(field.fieldKey))),
  Object.entries(pendingFiles.value).map(([key, file]) => [key, file.name, file.size]),
  Object.keys(rejectedFiles.value),
])
const guard = useUnsavedChangesGuard(inputSnapshot, {
  enabled: () => props.visible && baselineReady.value && !readOnly.value,
  deferInitialSnapshot: true,
})
// 同じ画面のまま行き先の値だけが変わる移動（戻るで別のチームへ等）も確かめる。
onBeforeRouteUpdate((to, from) => to.path === from.path || guard.confirmLeave())

watch(
  [() => props.visible, () => props.scopeType, () => props.scopeId, () => props.templateId, () => props.submissionId],
  () => {
    reset()
    if (props.visible) void load()
  },
  { immediate: true },
)

/** 直せない提出を開いたときは、編集ではなく内容の確認として見せる。 */
const title = computed(() => {
  if (ready.value && readOnly.value) return t('forms.submission.detail_title')
  return t(props.submissionId ? 'forms.answer.edit_title' : 'forms.answer.submit_title')
})

function answer(fieldKey: string): AnswerDraft {
  return answers.value[fieldKey] ?? emptyAnswerDraft()
}

const fieldId = (index: number) => `${idPrefix}-field-${index}`
const errorId = (index: number) => `${idPrefix}-error-${index}`

function options(field: FormFieldResponse): string[] {
  return parseOptionsJson(field.optionsJson).options
}

/** 選択肢から消えた保存済みの値も候補に残す（選択中として見せ、黙って落とさない）。 */
function multiOptions(field: FormFieldResponse): string[] {
  return [...new Set([...options(field), ...selectedOptions(answer(field.fieldKey).textValue)])]
}

/** 保存値が JSON の文字列配列でなく、選択状態として出せないか。 */
function isUnreadableSelection(fieldKey: string): boolean {
  return parseOptionsJson(answer(fieldKey).textValue).broken
}

function fileName(fieldKey: string): string | null {
  const pending = pendingFiles.value[fieldKey]
  if (pending) return pending.name
  return answer(fieldKey).fileKey?.split('/').at(-1) ?? null
}

function without<T>(record: Record<string, T>, key: string): Record<string, T> {
  return Object.fromEntries(Object.entries(record).filter(([k]) => k !== key))
}

function onFileChange(fieldKey: string, event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  // 同じファイルを選び直せるようにする。
  input.value = ''
  if (!file) return
  fieldErrors.value = without(fieldErrors.value, fieldKey)
  const rule = fileRule(fieldKey)
  // 0バイトは保存時に断られ、下書きだけが残るので、選んだ時点で止める。
  const reason = file.size === 0
    ? 'forms.file.empty'
    : file.size > rule.maxBytes
      ? rule.tooLarge
      : rule.types.includes(file.type) ? null : rule.invalidType
  if (reason) {
    // 直前に選んだ未送信のファイルを残すと、選んだつもりでないファイルが送られる。
    pendingFiles.value = without(pendingFiles.value, fieldKey)
    rejectedFiles.value = { ...rejectedFiles.value, [fieldKey]: t(reason) }
    return
  }
  rejectedFiles.value = without(rejectedFiles.value, fieldKey)
  pendingFiles.value = { ...pendingFiles.value, [fieldKey]: file }
}

/** 不正な選択があればそれだけを解く。無ければ選び直した分を取り消し、それも無ければ保存済みの添付を外す。 */
function removeFile(fieldKey: string) {
  if (rejectedFiles.value[fieldKey]) {
    rejectedFiles.value = without(rejectedFiles.value, fieldKey)
    return
  }
  if (pendingFiles.value[fieldKey]) {
    pendingFiles.value = without(pendingFiles.value, fieldKey)
    return
  }
  const current = answers.value[fieldKey]
  if (current) current.fileKey = null
}

const errorMessage = (fieldKey: string) => rejectedFiles.value[fieldKey] ?? fieldErrors.value[fieldKey]

function onMultiSelect(fieldKey: string, selected: string[] | null) {
  const target = answers.value[fieldKey]
  if (target) target.textValue = toMultiSelectValue(selected)
}

/** 項目ごとの入力の現在値（送る形・選んだ添付・日付の手入力の正否）。 */
const fieldInputs = computed<Record<string, string>>(() => Object.fromEntries(fields.value.map((field) => {
  const key = field.fieldKey
  const file = pendingFiles.value[key]
  return [key, JSON.stringify([
    toValueRequest(field, answer(key)),
    file ? [file.name, file.size, file.lastModified] : null,
    field.fieldType === 'DATE' && dateValidation(key).invalid.value,
  ])]
})))
// 値が変わった項目のエラー（必須など）は古いので消す。ほかの項目のエラーは残す。
watch(fieldInputs, (next, previous) => {
  fieldErrors.value = Object.fromEntries(
    Object.entries(fieldErrors.value).filter(([key]) => next[key] === previous[key]),
  )
})

function openFileDialog(index: number) {
  document.getElementById(fieldId(index))?.click()
}

type SaveMode = 'draft' | 'submit' | 'update'

/**
 * 受付の終了で断られたときの案内（BE のエラーコードごと）。both はサーバーに下書きが無く保存も提出もできないとき、
 * submit は下書き・差戻しがあり提出だけできないとき。
 */
const ENDED_NOTICES: Record<string, { both: string, submit: string }> = {
  FORM_006: { both: 'forms.answer.publication_closed', submit: 'forms.answer.publication_closed_submit' },
  FORM_012: { both: 'forms.answer.deadline_closed', submit: 'forms.answer.deadline_closed_submit' },
}

function validate(mode: SaveMode): boolean {
  const errors: Record<string, string> = {}
  for (const field of fields.value) {
    const key = field.fieldKey
    if (field.fieldType === 'DATE' && dateValidation(key).invalid.value) {
      errors[key] = t('common.dateInputInvalid')
      continue
    }
    if (mode === 'draft' || !field.isRequired) continue
    if (mode === 'update' && !answeredAtOpen.has(key)) continue
    if (pendingFiles.value[key] || isFieldAnswered(field.fieldType, answer(key))) continue
    const label = field.fieldLabel || key
    errors[key] = t(field.fieldType === 'CHECKBOX' ? 'forms.answer.checkbox_required' : 'forms.answer.required', { label })
  }
  fieldErrors.value = errors
  return Object.keys(errors).length === 0
}

/** サーバーが拒否を返した失敗。応答が無い・5xx は、処理されたかどうか分からない。 */
function isRejected(error: unknown): boolean {
  const code = getLoadErrorHttpStatus(error)
  return code !== undefined && code >= 400 && code < 500
}

/** 失敗の通知。応答が無いときは、汎用の文言ではなく、通信できなかったことと入力が残ることを伝える。 */
function notifyFailure(error: unknown, context: string, fallback?: string) {
  if (getLoadErrorHttpStatus(error) === undefined && !fallback) {
    errorReport.captureQuiet(error, { context })
    notification.error(t('forms.network.title'), t('forms.network.detail'))
    return
  }
  handleApiError(error, context, fallback)
}

const isOpenStatus = (value: SubmissionStatus) => value === 'DRAFT' || value === 'RETURNED'

async function save(mode: SaveMode) {
  if (saving.value || !ready.value || readOnly.value || notice.value) return
  if (mode === 'submit' && submitClosed.value) return
  const valid = validate(mode)
  if (!valid || Object.keys(rejectedFiles.value).length > 0) {
    await nextTick()
    focusFirstInvalid(bodyRef.value)
    return
  }
  saving.value = true
  const current = generation
  // 途中で対象が切り替わっても取り違えないよう、押した時点の内容を写しておく。
  const { scopeType, scopeId, templateId } = props
  const targetFields = [...fields.value]
  const drafts: Record<string, AnswerDraft> = Object.fromEntries(
    targetFields.map(field => [field.fieldKey, { ...answer(field.fieldKey) }]),
  )
  const files = { ...pendingFiles.value }
  const detached = [...detachedValues]
  const values = () => [...targetFields.map(field => toValueRequest(field, drafts[field.fieldKey]!)), ...detached]
  const context = 'form-submission-save'
  let id = draftId.value

  const succeed = () => {
    notification.success(t(mode === 'draft'
      ? 'forms.answer.draft_saved'
      : mode === 'submit' ? 'forms.answer.submitted' : 'forms.answer.updated'))
    if (current === generation) guard.markAsSaved()
    emit('saved')
    if (current === generation) emit('update:visible', false)
  }
  /** 案内は本文の先頭に出る。下の方を入力していても見えるようにする。 */
  const revealNotice = () => void nextTick(() =>
    bodyRef.value?.querySelector('[data-testid="form-submission-notice"]')?.scrollIntoView({ block: 'nearest' }))
  /** この画面からは保存できないと伝え、一覧を読み直させる。 */
  const block = (key: string) => {
    notification.warn(t(key))
    if (current === generation) {
      notice.value = key
      revealNotice()
    }
    emit('saved')
  }
  /** 締切超過・公開終了。下書き・差戻しがサーバーに在れば保存は通る（BE は下書きの新規作成と提出でだけ見る）。 */
  const closeAnswering = (keys: { both: string, submit: string }) => {
    if (id === null) {
      block(keys.both)
      return
    }
    notification.warn(t(keys.submit))
    if (current === generation) {
      submitClosed.value = keys.submit
      revealNotice()
    }
    emit('saved')
  }
  const fail = (error: unknown, fallback?: string) => {
    // 締切後・公開終了後は何度送っても断られるので、再試行を促さず、消えない案内を出して止める。
    const ended = getLoadErrorHttpStatus(error) === 409 ? ENDED_NOTICES[getApiErrorCode(error) ?? ''] : undefined
    if (ended) {
      closeAnswering(ended)
      return
    }
    notifyFailure(error, context, fallback)
    if (mode === 'submit' && id !== null) notification.warn(t('forms.answer.draft_kept'))
    if (id !== null) emit('saved')
  }
  const currentStatus = async (target: number) => {
    try {
      return (await formApi.getSubmission(scopeType, scopeId, target)).data.status
    } catch (error) {
      errorReport.captureQuiet(error, { context })
      return null
    }
  }
  /** 保存済みの回答が、直前に送った内容と同じか。サーバーの丸めで違って見えないよう、画面の形に戻して比べる。 */
  const isSameContent = (saved: FormSubmissionResponse, sent: SubmissionValueRequest[]) => {
    const restored = targetFields.map(field =>
      toValueRequest(field, toAnswerDraft(saved.values.find(v => v.fieldKey === field.fieldKey))))
    return JSON.stringify(restored) === JSON.stringify(sent)
  }
  /** 409 で断られた理由が、他で状態が進んだためなら、そう伝えて true。 */
  const blockedByStatus = async (error: unknown, target: number) => {
    if (getLoadErrorHttpStatus(error) !== 409) return false
    const actual = await currentStatus(target)
    if (actual === null) return false
    if (mode === 'update') {
      if (actual !== 'APPROVED' && actual !== 'REJECTED') return false
      block('forms.answer.update_locked')
    } else {
      if (isOpenStatus(actual)) return false
      block('forms.answer.already_submitted')
    }
    return true
  }

  try {
    // 別のタブで提出済みになっていたら、古い画面の内容で上書きしない。
    // 状態を確かめられないまま保存すると上書きになりうるので、何も送らない。
    if (id !== null && mode !== 'update') {
      let actual: SubmissionStatus
      try {
        actual = (await formApi.getSubmission(scopeType, scopeId, id)).data.status
      } catch (error) {
        if (getLoadErrorHttpStatus(error) === undefined) {
          notifyFailure(error, context)
        } else {
          errorReport.captureQuiet(error, { context })
          notification.warn(t('forms.answer.save_unverified'))
        }
        return
      }
      if (!isOpenStatus(actual)) {
        block('forms.answer.already_submitted')
        return
      }
    }

    let beforeId = 0
    if (id === null) {
      try {
        if (lostCreate === null) {
          const latest = await formApi.listMySubmissions(scopeType, scopeId, { templateId, size: 1 })
          beforeId = latest.data[0]?.id ?? 0
        } else {
          // 前の作成が届いていたかを確かめ、届いていれば2件目を作らない。
          beforeId = lostCreate.beforeId
          const { sent } = lostCreate
          const recent = await formApi.listMySubmissions(scopeType, scopeId, { templateId, size: 20 })
          const created = recent.data.filter(submission => submission.id > beforeId)
          const drafted = created.filter(submission => submission.status === 'DRAFT')
          const delivered = created.some(submission => submission.status !== 'DRAFT' && isSameContent(submission, sent))
          const draft = drafted.find(submission => isSameContent(submission, sent))
          if (!delivered && draft) {
            id = draft.id
            if (current === generation) draftId.value = id
          } else if (created.length > 0) {
            block(!delivered && drafted.length > 0 ? 'forms.answer.other_draft' : 'forms.answer.already_submitted')
            return
          }
        }
      } catch (error) {
        if (lostCreate === null) {
          fail(error)
        } else {
          errorReport.captureQuiet(error, { context })
          notification.warn(t('forms.answer.retry_unverified'))
        }
        return
      }
    }
    const create = async (submitImmediately: boolean) => {
      const sent = values()
      try {
        return await formApi.createSubmission(scopeType, scopeId, { templateId, submitImmediately, values: sent })
      } catch (error) {
        if (!isRejected(error) && current === generation) lostCreate = { beforeId, sent }
        throw error
      }
    }

    if (id === null && Object.keys(files).length === 0) {
      try {
        await create(mode === 'submit')
      } catch (error) {
        if (mode === 'submit' && !isRejected(error)) {
          notifyFailure(error, context)
          notification.warn(t('forms.answer.submit_unknown'))
          emit('saved')
        } else {
          fail(error)
        }
        return
      }
      succeed()
      return
    }

    if (id === null) {
      try {
        id = (await create(false)).data.id
      } catch (error) {
        fail(error)
        return
      }
      if (current === generation) draftId.value = id
    }

    const uploaded: Record<string, string> = {}
    try {
      for (const [fieldKey, file] of Object.entries(files)) {
        uploaded[fieldKey] = await formApi.uploadSubmissionFile(scopeType, scopeId, id, fieldKey, file)
        drafts[fieldKey]!.fileKey = uploaded[fieldKey]
      }
    } catch (error) {
      fail(error, t('forms.file.upload_failed'))
      return
    }

    try {
      await formApi.updateSubmission(scopeType, scopeId, id, { submitImmediately: false, values: values() })
    } catch (error) {
      if (!await blockedByStatus(error, id)) fail(error)
      return
    }
    if (current === generation) {
      for (const [fieldKey, fileKey] of Object.entries(uploaded)) {
        const target = answers.value[fieldKey]
        if (target) target.fileKey = fileKey
      }
      pendingFiles.value = {}
      guard.markAsSaved()
    }

    if (mode === 'submit') {
      try {
        await formApi.submitSubmission(scopeType, scopeId, id)
      } catch (error) {
        if (isRejected(error)) {
          if (!await blockedByStatus(error, id)) fail(error)
          return
        }
        // 応答が取れなかった。提出できたかどうかを取り直して確かめる。
        let actual: SubmissionStatus
        try {
          actual = (await formApi.getSubmission(scopeType, scopeId, id)).data.status
        } catch (refetchError) {
          notifyFailure(refetchError, context)
          notification.warn(t('forms.answer.submit_unknown'))
          emit('saved')
          return
        }
        if (isOpenStatus(actual)) {
          fail(error)
          return
        }
      }
    }
    succeed()
  } finally {
    if (current === generation) saving.value = false
  }
}

const submit = () => save('submit')
const saveDraft = () => save('draft')
const update = () => save('update')

function close() {
  if (saving.value || !guard.confirmLeave()) return
  emit('update:visible', false)
}

defineExpose({ submit, saveDraft })
</script>

<template>
  <Dialog
    :visible="visible"
    :header="title"
    :style="{ width: '600px' }"
    :breakpoints="{ '640px': '95vw' }"
    :closable="!saving"
    :close-on-escape="!saving"
    modal
    @update:visible="close"
  >
    <div v-if="loading" class="flex items-center justify-center py-8">
      <LoadingBounce />
    </div>

    <DashboardErrorState
      v-else-if="loadFailed"
      testid="form-submission-load-error"
      :error="loadError"
      @retry="load"
    />

    <div v-else-if="template" ref="bodyRef" class="flex flex-col gap-4 [overflow-wrap:anywhere]">
      <Message v-if="notice || submitClosed" severity="warn" :closable="false" data-testid="form-submission-notice">
        {{ t(notice ?? submitClosed!) }}
      </Message>

      <div
        v-if="template.content?.description"
        class="rounded bg-surface-100 p-3 text-sm dark:bg-surface-800"
      >
        {{ template.content.description }}
      </div>

      <p v-if="template.timeline?.deadline" class="text-sm text-surface-500" data-testid="form-submission-deadline">
        {{ t('forms.deadline_value', { date: formatDateTime(template.timeline.deadline) }) }}
      </p>

      <div
        v-for="(field, index) in fields"
        :key="field.fieldKey"
        :data-testid="`form-field-${field.fieldKey}`"
        :data-invalid="errorMessage(field.fieldKey) || (field.fieldType === 'DATE' && dateValidation(field.fieldKey).invalid.value) ? 'true' : undefined"
        class="min-w-0"
      >
        <p v-if="field.fieldType === 'LABEL'" class="text-sm font-medium">
          {{ field.fieldLabel || field.fieldKey }}
        </p>
        <label v-else :id="`${fieldId(index)}-label`" :for="fieldId(index)" class="mb-1 block text-sm font-medium">
          {{ field.fieldLabel || field.fieldKey }}
          <span v-if="field.isRequired" class="text-red-500">*</span>
        </label>

        <template v-if="field.fieldType === 'LABEL'" />

        <Textarea
          v-else-if="field.fieldType === 'TEXTAREA'"
          :id="fieldId(index)"
          v-model="answers[field.fieldKey]!.textValue"
          rows="3"
          class="w-full"
          :disabled="inputDisabled"
          :invalid="!!fieldErrors[field.fieldKey]"
          :aria-describedby="fieldErrors[field.fieldKey] ? errorId(index) : undefined"
          :placeholder="field.placeholder || ''"
        />

        <InputNumber
          v-else-if="field.fieldType === 'NUMBER'"
          v-model="answers[field.fieldKey]!.numberValue"
          :input-id="fieldId(index)"
          class="w-full"
          :disabled="inputDisabled"
          :max-fraction-digits="4"
          :invalid="!!fieldErrors[field.fieldKey]"
          :placeholder="field.placeholder || ''"
        />

        <!-- 日付の注意書きは日付欄の枠内に置く -->
        <div v-else-if="field.fieldType === 'DATE'">
          <DatePicker
            v-model="answers[field.fieldKey]!.dateValue"
            :input-id="fieldId(index)"
            date-format="yy-mm-dd"
            class="w-full"
            show-icon
            :disabled="inputDisabled"
            :invalid="dateValidation(field.fieldKey).invalid.value || !!fieldErrors[field.fieldKey]"
            v-on="dateValidation(field.fieldKey).listeners"
          />
          <small
            v-if="dateValidation(field.fieldKey).invalid.value && !fieldErrors[field.fieldKey]"
            class="text-sm text-red-600"
            role="alert"
          >{{ t('common.dateInputInvalid') }}</small>
        </div>

        <div v-else-if="field.fieldType === 'SELECT' || field.fieldType === 'RADIO'">
          <Select
            v-model="answers[field.fieldKey]!.textValue"
            :label-id="fieldId(index)"
            :aria-labelledby="`${fieldId(index)}-label`"
            :options="options(field)"
            class="w-full"
            :pt="SELECT_WRAP"
            :disabled="inputDisabled"
            :invalid="!!fieldErrors[field.fieldKey]"
            :placeholder="field.placeholder || $t('forms.answer.select')"
          />
          <small v-if="options(field).length === 0" class="text-sm text-orange-600">
            {{ t('forms.answer.options_unavailable') }}
          </small>
        </div>

        <div v-else-if="field.fieldType === 'MULTI_SELECT'">
          <MultiSelect
            :model-value="selectedOptions(answers[field.fieldKey]!.textValue)"
            :input-id="fieldId(index)"
            :aria-labelledby="`${fieldId(index)}-label`"
            :options="multiOptions(field)"
            display="chip"
            :show-toggle-all="false"
            class="w-full"
            :pt="MULTI_SELECT_WRAP"
            :disabled="inputDisabled"
            :invalid="!!fieldErrors[field.fieldKey]"
            :placeholder="field.placeholder || $t('forms.answer.select')"
            @update:model-value="onMultiSelect(field.fieldKey, $event)"
          >
            <!-- 閲覧だけ・保存中は外せないので × を出さない -->
            <template #chip="{ value, removeCallback }">
              <Chip
                :label="String(value)"
                class="max-w-full"
                :removable="!inputDisabled"
                @remove="removeCallback($event, value)"
              />
            </template>
          </MultiSelect>
          <small v-if="isUnreadableSelection(field.fieldKey)" class="block break-all text-sm text-orange-600">
            {{ t('forms.answer.multi_value_unreadable', { value: answers[field.fieldKey]!.textValue }) }}
          </small>
          <small v-if="options(field).length === 0" class="block text-sm text-orange-600">
            {{ t('forms.answer.options_unavailable') }}
          </small>
        </div>

        <div v-else-if="field.fieldType === 'CHECKBOX'" class="flex min-h-11 items-center">
          <Checkbox
            :model-value="answers[field.fieldKey]!.textValue === 'true'"
            :input-id="fieldId(index)"
            binary
            :disabled="inputDisabled"
            :invalid="!!fieldErrors[field.fieldKey]"
            @update:model-value="answers[field.fieldKey]!.textValue = $event ? 'true' : 'false'"
          />
        </div>

        <div v-else-if="field.fieldType === 'FILE' || field.fieldType === 'SIGNATURE'" class="flex flex-col gap-1">
          <p v-if="fileName(field.fieldKey)" class="break-all text-sm">
            {{ t('forms.file.attached', { name: fileName(field.fieldKey)! }) }}
          </p>
          <!-- 提出済みの編集では添付を差し替えられない（保存済みの添付はそのまま保持する） -->
          <template v-if="!isSubmittedEdit">
            <input
              :id="fieldId(index)"
              type="file"
              class="sr-only"
              tabindex="-1"
              :accept="fileRule(field.fieldKey).types.join(',')"
              :disabled="saving"
              :aria-describedby="errorMessage(field.fieldKey) ? errorId(index) : undefined"
              @change="onFileChange(field.fieldKey, $event)"
            >
            <div class="flex flex-wrap gap-2">
              <Button
                :label="fileName(field.fieldKey) ? $t('forms.file.replace') : $t('forms.file.choose')"
                :aria-label="`${field.fieldLabel || field.fieldKey} ${fileName(field.fieldKey) ? t('forms.file.replace') : t('forms.file.choose')}`"
                icon="pi pi-upload"
                severity="secondary"
                outlined
                class="min-h-11"
                :disabled="saving"
                @click="openFileDialog(index)"
              />
              <Button
                v-if="fileName(field.fieldKey) || rejectedFiles[field.fieldKey]"
                :label="$t('forms.file.remove')"
                :aria-label="`${field.fieldLabel || field.fieldKey} ${t('forms.file.remove')}`"
                :data-testid="`form-file-remove-${field.fieldKey}`"
                icon="pi pi-times"
                severity="secondary"
                text
                class="min-h-11"
                :disabled="saving"
                @click="removeFile(field.fieldKey)"
              />
            </div>
            <small class="text-surface-500">{{ t(fileRule(field.fieldKey).hint) }}</small>
          </template>
        </div>

        <InputText
          v-else
          :id="fieldId(index)"
          v-model="answers[field.fieldKey]!.textValue"
          class="w-full"
          :disabled="inputDisabled"
          :invalid="!!fieldErrors[field.fieldKey]"
          :aria-describedby="fieldErrors[field.fieldKey] ? errorId(index) : undefined"
          :placeholder="field.placeholder || ''"
        />

        <small v-if="errorMessage(field.fieldKey)" :id="errorId(index)" class="text-red-500" role="alert">{{ errorMessage(field.fieldKey) }}</small>
      </div>
    </div>

    <template #footer>
      <div class="flex flex-wrap justify-end gap-2">
        <Button
          :label="ready && readOnly ? $t('button.close') : $t('button.cancel')"
          data-testid="form-submission-close"
          text
          :disabled="saving"
          @click="close"
        />
        <template v-if="ready && !readOnly">
          <Button
            v-if="isSubmittedEdit"
            :label="$t('button.update')"
            data-testid="form-submission-update"
            icon="pi pi-check"
            :loading="saving"
            :disabled="saving || !!notice"
            @click="update"
          />
          <template v-else>
            <Button
              :label="$t('forms.answer.save_draft')"
              data-testid="form-submission-save-draft"
              icon="pi pi-save"
              severity="secondary"
              outlined
              :disabled="saving || !!notice"
              @click="saveDraft"
            />
            <Button
              :label="$t('forms.answer.submit')"
              data-testid="form-submission-submit"
              icon="pi pi-check"
              :loading="saving"
              :disabled="saving || !!notice || !!submitClosed"
              @click="submit"
            />
          </template>
        </template>
      </div>
    </template>
  </Dialog>
</template>
