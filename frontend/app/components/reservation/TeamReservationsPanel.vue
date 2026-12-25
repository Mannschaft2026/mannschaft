<script setup lang="ts">
import type { ReservationSettingsResponse, ReservationLineResponse } from '~/types/reservation'
import type { components } from '~/types/generated'

type ReservationMenuResponse = components['schemas']['ReservationMenuResponse']
type SlotTemplateResponse = components['schemas']['SlotTemplateResponse']
type RecurringBlockedTimeResponse = components['schemas']['RecurringBlockedTimeResponse']

const props = withDefaults(defineProps<{
  teamId: string
  /** 独立管理ページが取得したチームのtimezone。未指定時は従来のshell値を使う。 */
  teamTimezone?: string
  /** 管理者権限を持つ利用者に管理UIを表示するか。メンバー表示では false。 */
  managementView?: boolean
  /**
   * チーム／組織シェル配下の子ページからだけ true。ページを成立させる主取得（枠グリッド・チーム予約一覧）が
   * 403/404 のとき共通の「見つかりません」表示へ置き換える（CMP-261125-1108）。シェル外の利用では false のまま。
   * 予約設定の取得は安全側フォールバックの補助取得なので判定に使わない（非所属×公開予約 OFF は従来の案内文）。
   */
  scopeNotFoundOnDenied?: boolean
}>(), {
  teamTimezone: undefined,
  managementView: true,
  scopeNotFoundOnDenied: false,
})

const { t } = useI18n()
const { team } = useTeamShellContext()
const teamTimezone = computed(() => props.teamTimezone ?? team.value?.timezone ?? 'Asia/Tokyo')
const { canManageReservation, isDeputyWithoutManage, isMember, roleName, loadPermissions }
  = useReservationPermission(computed(() => props.teamId))

/**
 * 管理者レンズがメンバー表示のときは、実ロールが管理者でも利用者向けUIへ切り替える。
 * 管理操作を出すのは ADMIN と MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN だけ（CMP-261225-0240。両者は同じ操作）。
 */
const isManagementView = computed(() => props.managementView && canManageReservation.value)
/** MANAGE_RESERVATIONS を持たない DEPUTY_ADMIN: 予約対象タブで呼び方の設定と案内文だけを出す（Q1）。 */
const isResourceNameOnlyView = computed(() => props.managementView && isDeputyWithoutManage.value)
/** 予約対象タブ（呼び方の設定を含む）を出すか。 */
const isManageTabVisible = computed(() => isManagementView.value || isResourceNameOnlyView.value)

/** 呼称の動的差し込み（F03.4.5 §5.2）: 管理タブ名・件数バッジに使う。 */
const { resourceName, load: loadResourceName } = useResourceName(computed(() => props.teamId))

const permissionsLoaded = ref(false)
// nullは初期・取得失敗・未所属のいずれでも管理権限の確定に使わない。book/listは常に選択可能。
const permissionsResolved = computed(() => permissionsLoaded.value && roleName.value !== null)
const activeTab = useReservationTab(isManageTabVisible, permissionsResolved, isManagementView)

/** 使い方ガイドモーダルの表示状態。 */
const showGuide = ref(false)

// 予約タブの表示はマトリックス（機能H SlotMatrixPicker）に一本化した。
// 旧リスト表示（SlotPicker）・旧staff軸グリッド（SlotGridPicker）と表示切替 UI・
// localStorage の表示選好は撤去済み（マスター裁可 2026-08-04）。
const showBookDialog = ref(false)
const selectedSlot = ref({ slotId: 0, lineId: 0, lineName: '', date: '', startTime: '', endTime: '' })

/** 予約直後の再読込用 ref。既存 MatchRequestList 等と同一パターン（defineExpose({ refresh })）。 */
type Refreshable = { refresh: () => void | Promise<void> }
const slotMatrixPickerRef = ref<Refreshable | null>(null)
const reservationListRef = ref<Refreshable | null>(null)
/** 自分のキャンセル待ち一覧（W2-4-FE）。予約成立時に WAITING→CONVERTED で消え得るため onReserved から再読込する。 */
const myWaitlistListRef = ref<Refreshable | null>(null)

/** 詳細設定カードの選択状態（初期は詳細なし） */
const advancedSettingsValue = ref<string | null>(null)

/**
 * 「予約対象の管理」タブ内セクション（ライン/メニュー/週間テンプレート/枠管理）のアコーディオン開閉状態。
 * 初期は全閉（ADHD配慮=脳内摩擦削減。F03.4.5 §UX改善5点の2)）。multiple=true のため配列で複数開閉を保持する。
 */
const selectedManagementSection = ref<string | null>(null)

/** アコーディオン件数バッジ用の子コンポーネント参照（既存 FriendFolderList/friend-folders.vue と同一パターン）。 */
const lineManagerRef = ref<{ refresh: () => Promise<void>; items: ReservationLineResponse[] } | null>(null)
const menuManagerRef = ref<{ refresh: () => Promise<void>; items: ReservationMenuResponse[] } | null>(null)
// 検分指摘（軽4）: 週間スケジュールのバッジは「枠テンプレ＋定期予約不可」の合算件数を表すため、
// recurringItems（WeeklyScheduleManager 側で追加 expose・§4.5）も型に含める。
const slotTemplateManagerRef = ref<{
  refresh: () => Promise<void>
  items: SlotTemplateResponse[]
  recurringItems: RecurringBlockedTimeResponse[]
} | null>(null)
const businessHoursManagerRef = ref<{ refresh: () => Promise<void> } | null>(null)

const lineCount = computed(() => lineManagerRef.value?.items?.length ?? 0)
const menuCount = computed(() => menuManagerRef.value?.items?.length ?? 0)
/**
 * 週間スケジュールセクションの件数バッジ（検分指摘・軽4）。
 * 「枠テンプレのみ」を数えていたため、定期予約不可枠だけ登録したチームで実データがあるのに
 * バッジが (0) と表示され利用者を欺いていた。枠テンプレ＋定期予約不可ルールの合算に修正する。
 */
const weeklyScheduleCount = computed(() =>
  (slotTemplateManagerRef.value?.items?.length ?? 0)
  + (slotTemplateManagerRef.value?.recurringItems?.length ?? 0),
)

type ManagementCard = {
  key: string
  icon: string
  titleKey: string
  descriptionKey: string
  count?: () => number
}

const managementCards: ManagementCard[] = [
  { key: 'business_hours', icon: 'pi pi-clock', titleKey: 'reservation.management.cards.business_hours.title', descriptionKey: 'reservation.management.cards.business_hours.description' },
  { key: 'lines', icon: 'pi pi-list', titleKey: 'reservation.management.cards.lines.title', descriptionKey: 'reservation.management.cards.lines.description', count: () => lineCount.value },
  { key: 'menus', icon: 'pi pi-book', titleKey: 'reservation.management.cards.menus.title', descriptionKey: 'reservation.management.cards.menus.description', count: () => menuCount.value },
  { key: 'weekly_schedule', icon: 'pi pi-calendar', titleKey: 'reservation.management.cards.weekly_schedule.title', descriptionKey: 'reservation.management.cards.weekly_schedule.description', count: () => weeklyScheduleCount.value },
  { key: 'exception_day', icon: 'pi pi-calendar-times', titleKey: 'reservation.management.cards.exception_day.title', descriptionKey: 'reservation.management.cards.exception_day.description' },
  { key: 'advanced', icon: 'pi pi-sliders-h', titleKey: 'reservation.management.cards.advanced.title', descriptionKey: 'reservation.management.cards.advanced.description' },
]

const managementGuideSection = ref<string | null>(null)
function selectManagementSection(section: string) {
  selectedManagementSection.value = section
  advancedSettingsValue.value = section === 'advanced' ? 'advanced' : null
}

function openManagementGuide(section: string) {
  managementGuideSection.value = section
  showGuide.value = true
}

/**
 * ④週間スケジュールの空状態から「①営業時間を設定する」導線が押されたとき、
 * 営業時間セクションを開いてスクロールする（F03.4.5 §3.2・S-11）。
 */
function openBusinessHoursSection() {
  selectedManagementSection.value = 'business_hours'
  if (import.meta.client) {
    nextTick(() => {
      document.getElementById('reservation-business-hours-section')
        ?.scrollIntoView({ behavior: 'smooth', block: 'start' })
    })
  }
}

/**
 * 「枠ゼロ」空状態の管理者CTA（SlotMatrixPicker @manage-slots）から呼ばれる。
 * 予約対象タブへ切り替えたうえで④週間スケジュールセクションを開いてスクロールする
 * （予約対象ゼロの manageLines がタブ切替のみなのに対し、こちらは次の一手＝枠作成まで届ける）。
 */
function openWeeklyScheduleSection() {
  activeTab.value = 2
  selectedManagementSection.value = 'weekly_schedule'
  if (import.meta.client) {
    nextTick(() => {
      document.getElementById('reservation-weekly-schedule-section')
        ?.scrollIntoView({ behavior: 'smooth', block: 'start' })
    })
  }
}

/** 営業時間の保存成功時に予約設定キャッシュ（hasBusinessHours）を最新化する。 */
function onBusinessHoursSaved() {
  void loadReservationSettings()
}

// === 予約設定（PUBLIC許可フラグ） ===
const reservationSettings = ref<ReservationSettingsResponse | null>(null)
const settingsLoading = ref(false)

/** 所属者（SUPPORTER含む）判定。BE の ReservationService 認可ゲート（memberships 経由の isMember）と定義を揃える */
const isAffiliated = computed<boolean>(() => isMember.value || roleName.value === 'SUPPORTER')

/** 非所属ユーザーに予約導線を表示するか。設定OFFかつ非所属の場合は案内文に切り替え */
const canBook = computed<boolean>(() => {
  // 所属者（ADMIN/DEPUTY_ADMIN/MEMBER/SUPPORTER）は常に予約可
  if (isAffiliated.value) return true
  // 非所属（GUEST/未ログイン）: allowPublicReservation が true の場合のみ可
  return reservationSettings.value?.allowPublicReservation === true
})

async function loadReservationSettings() {
  settingsLoading.value = true
  try {
    const { getReservationSettings } = useReservationApi()
    const res = await getReservationSettings(props.teamId)
    reservationSettings.value = res.data
  }
  catch {
    // 取得失敗は安全方向（allowPublicReservation=false）に fallback。
    // 補助取得のため 403/404 でもページ全体は置き換えない（主取得の枠グリッド・予約一覧で判定する。CMP-261125-1108）
    reservationSettings.value = null
  }
  finally {
    settingsLoading.value = false
  }
}

/**
 * 予約確定直後（ReservationForm の @reserved）に、表示中の枠（空き状況）と予約一覧を再読込する。
 * 再読込を怠ると「予約確定→ダイアログを閉じても枠が空きありのまま／一覧に反映されない」というズレが
 * 再読込（タブ切替やページ再訪）まで残ってしまうため、ここで能動的に再読込する（根治治療）。
 */
function onReserved() {
  slotMatrixPickerRef.value?.refresh()
  reservationListRef.value?.refresh()
  // 予約成立で自分の WAITING が CONVERTED に消し込まれている可能性があるため再読込する（W2-4-FE）。
  myWaitlistListRef.value?.refresh()
}

/**
 * 予約一覧タブでの操作（承認/却下/キャンセル、ReservationList の @changed）直後に、
 * 予約するタブ（マトリックス）の空き表示を再読込する（#2179「予約→一覧」の逆方向）。
 * 一覧タブが非アクティブでも Picker はマウント済み（TabPanels 非 lazy）のため refresh は常に有効。
 * ReservationList 自身は既に loadReservations() 済みのため reservationListRef は対象外。
 */
function onSlotsChanged() {
  slotMatrixPickerRef.value?.refresh()
}

/**
 * SlotMatrixPicker のキャンセル待ちダイアログで登録/取消が成功した（W2-4-FE）。
 * 「自分のキャンセル待ち」一覧（予約一覧タブ）を再読込する。
 */
function onWaitlistChanged() {
  myWaitlistListRef.value?.refresh()
}

function onSlotSelected(
  slotId: number,
  lineId: number,
  lineName: string,
  date: string,
  startTime: string,
  endTime: string,
) {
  selectedSlot.value = { slotId, lineId, lineName, date, startTime, endTime }
  showBookDialog.value = true
}

/** ReservationPublicToggle から emit される変更を受け取りキャッシュを更新する */
function onPublicToggleChanged(value: boolean) {
  if (reservationSettings.value) {
    reservationSettings.value = { ...reservationSettings.value, allowPublicReservation: value }
  }
  else {
    reservationSettings.value = { allowPublicReservation: value }
  }
}

/** ReservationPolicySettings から emit される変更を受け取りキャッシュを更新する */
function onPolicyChanged(
  approvalMode: 'AUTO' | 'MANUAL',
  cancelDeadlineHours: number,
  remindBeforeHours: string,
) {
  reservationSettings.value = {
    ...(reservationSettings.value ?? {}),
    approvalMode,
    cancelDeadlineHours,
    remindBeforeHours,
  }
}

/**
 * 呼称設定（ReservationResourceNameSettings）の保存成功時: 予約設定キャッシュを最新化し、
 * 同一テーブル上で独立フェッチしている他コンポーネント（LineManager・SlotMatrixPicker）の
 * 呼称表示も再読込する（各コンポーネントの useResourceName は独立フェッチのため
 * 明示的に refresh を連鎖させないと画面上の呼称表示が古いまま残る）。
 */
function onResourceNameChanged() {
  void loadReservationSettings()
  void loadResourceName()
  void lineManagerRef.value?.refresh()
  void slotMatrixPickerRef.value?.refresh()
}

onMounted(async () => {
  const result = await loadPermissions()
  permissionsLoaded.value = result.ok
  await loadReservationSettings()
  await loadResourceName()
})
</script>

<template>
  <div>
    <!-- ツールバー: 使い方ガイド入口（常時表示）-->
    <div class="mb-3 flex items-center justify-end">
      <Button
        icon="pi pi-question-circle"
        :label="t('reservation.team_guide.help_button')"
        text
        size="small"
        @click="managementGuideSection = null; showGuide = true"
      />
    </div>

    <Tabs v-model:value="activeTab">
      <TabList>
        <Tab :value="0">{{ t('reservation.tab.book') }}</Tab>
        <!-- メンバー表示（実ロールの非管理者・SUPPORTER含む）は「自分の予約」。
             管理者表示（mode=team）は従来通り「予約一覧」。 -->
        <Tab :value="1">{{ isManagementView ? t('reservation.tab.list') : t('reservation.tab.my_reservations') }}</Tab>
        <!-- ②予約対象タブ: ADMIN と MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN は全機能、持たない DEPUTY_ADMIN は
             呼び方の設定のみ（CMP-261225-0240）。緊急休業タブは管理できる人だけ -->
        <Tab v-if="isManageTabVisible" :value="2">{{ t('reservation.tab.line_manage', { resourceName }) }}</Tab>
        <Tab v-if="isManagementView" :value="3">{{ t('reservation.tab.emergency_closure') }}</Tab>
      </TabList>
      <TabPanels>
        <!-- 予約タブ: 非所属かつ設定OFFの場合は案内文を表示 -->
        <TabPanel :value="0">
          <div v-if="settingsLoading" class="py-8 text-center">
            <Skeleton height="4rem" width="100%" />
          </div>
          <template v-else-if="canBook">
            <!-- 予約枠の表示はマトリックス一本（旧リスト/旧staff軸グリッドは撤去済み）。
                 TabPanels は非 lazy のためタブ切替でも破棄されず、KeepAlive は不要。 -->
            <SlotMatrixPicker
              ref="slotMatrixPickerRef"
              :team-id="props.teamId"
              :team-timezone="teamTimezone"
              :can-manage-reservation="isManagementView"
              :scope-not-found-on-denied="props.scopeNotFoundOnDenied"
              @slot-selected="onSlotSelected"
              @manage-lines="activeTab = 2"
              @manage-slots="openWeeklyScheduleSection"
              @reserved="onReserved"
              @waitlist-changed="onWaitlistChanged"
            />
          </template>
          <div v-else class="rounded-lg border border-surface-200 p-6 text-center dark:border-surface-700">
            <i class="pi pi-lock mb-3 block text-3xl text-surface-400" />
            <p class="text-sm font-medium text-surface-700 dark:text-surface-300">
              {{ t('reservation.book.not_affiliated_notice') }}
            </p>
            <p class="mt-1 text-xs text-surface-500">
              {{ t('reservation.book.not_affiliated_hint') }}
            </p>
          </div>
        </TabPanel>

        <!-- 予約一覧タブ: 管理者はチーム全件、非管理者は自分の予約のみ（他人の氏名・予約は非表示）-->
        <TabPanel :value="1">
          <!-- 自分のキャンセル待ち（F03.4.5 §6.1 W2-4-FE）。既存タブ内に埋め込み・新規ページは作らない -->
          <div class="mb-6">
            <ReservationMyWaitlistList ref="myWaitlistListRef" :team-id="props.teamId" />
          </div>
          <ReservationList
            v-if="isManagementView"
            ref="reservationListRef"
            :team-id="props.teamId"
            :can-manage="true"
            mode="team"
            :scope-not-found-on-denied="props.scopeNotFoundOnDenied"
            @changed="onSlotsChanged"
          />
          <ReservationList
            v-else
            ref="reservationListRef"
            :team-id="props.teamId"
            :can-manage="false"
            mode="mine"
            @changed="onSlotsChanged"
          />
        </TabPanel>

        <!-- ②予約対象タブ: 管理できる人（ADMIN・MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN）=全管理機能 /
             持たない DEPUTY_ADMIN=呼び方の設定のみ（CMP-261225-0240）。 -->
        <TabPanel v-if="isManageTabVisible" :value="2">
          <!-- 管理できる人: ライン管理 + メニュー管理 + 週間テンプレート + 枠管理 + 詳細設定アコーディオン -->
          <template v-if="isManagementView">
          <!-- 管理セクション群（初期は全閉・ADHD配慮で脳内摩擦削減。件数バッジ付き）
               並び順は初期セットアップの思考順（F03.4.5 §3.2 確定）:
               ①営業時間 → ②予約対象 → ③メニュー → ④週間スケジュール → ⑤例外日カレンダー → ⑥詳細設定（Accordion外・下部）。 -->
          <!-- 注意: AccordionContent に lazy を付けると閉状態の子が非マウントになり、件数バッジ（子の defineExpose({ items }) 参照）が機能しなくなる。常時マウント前提のため lazy 禁止 -->
          <div
            class="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3"
            data-testid="reservation-management-cards"
          >
            <div
              v-for="card in managementCards"
              :key="card.key"
              class="flex min-h-11 items-center gap-3 rounded-lg border p-3 transition hover:border-primary hover:bg-primary/5"
              :class="selectedManagementSection === card.key ? 'border-primary bg-primary/5 ring-1 ring-primary' : 'border-surface-200 dark:border-surface-700'"
              :data-testid="`management-card-${card.key}`"
            >
              <button
                type="button"
                class="flex min-h-11 min-w-0 flex-1 items-center gap-3 text-left"
                :aria-pressed="selectedManagementSection === card.key"
                @click="selectManagementSection(card.key)"
              >
                <i :class="card.icon" class="text-primary" aria-hidden="true" />
                <span class="min-w-0 flex-1">
                  <span class="block text-sm font-medium text-surface-700 dark:text-surface-300">{{ t(card.titleKey, { resourceName }) }}</span>
                  <span class="block text-xs text-surface-500">{{ t(card.descriptionKey, { resourceName, n: card.count?.() ?? 0 }) }}</span>
                </span>
                <span v-if="card.count" class="rounded-full bg-surface-100 px-2 py-0.5 text-xs text-surface-600 dark:bg-surface-700 dark:text-surface-300">{{ card.count() }}</span>
              </button>
              <span class="flex items-center gap-1">
                <Button
                  icon="pi pi-question-circle"
                  text
                  rounded
                  size="small"
                  class="min-h-11 min-w-11"
                  :aria-label="t('reservation.management.card_help', { label: t(card.titleKey, { resourceName }) })"
                  @click="openManagementGuide(card.key)"
                />
              </span>
            </div>
          </div>
          <div v-show="selectedManagementSection" class="mt-4 rounded-lg border border-surface-200 p-4 dark:border-surface-700">
            <!-- ①営業時間（BusinessHoursManager・F03.4.5 §3.2 新設） -->
            <section v-show="selectedManagementSection === 'business_hours'" id="reservation-business-hours-section">
                <ReservationBusinessHoursManager
                  ref="businessHoursManagerRef"
                  :team-id="props.teamId"
                  :disabled="!canManageReservation"
                  @saved="onBusinessHoursSaved"
                />
            </section>

            <!-- ②予約対象（呼称設定＋LineManager。呼称設定は F03.4.5 §5.1: セクション先頭に配置） -->
            <section v-show="selectedManagementSection === 'lines'">
                <div class="mb-4">
                  <!-- 呼称設定は DEPUTY_ADMIN なら MANAGE_RESERVATIONS が無くても編集可（CMP-261225-0240 Q1）。ライン管理は ADMIN と MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN だけ -->
                  <ReservationResourceNameSettings
                    :team-id="props.teamId"
                    :disabled="!isManagementView"
                    @changed="onResourceNameChanged"
                  />
                </div>
                <LineManager ref="lineManagerRef" :team-id="props.teamId" />
            </section>

            <!-- ③メニュー管理セクション（機能E・F03.4.1） -->
            <section v-show="selectedManagementSection === 'menus'">
                <MenuManager ref="menuManagerRef" :team-id="props.teamId" />
            </section>

            <!-- ④週間スケジュール管理セクション（旧 SlotTemplateManager・F03.4.2/F03.4.5 §3.2）。
                 ラベルは「枠テンプレ」限定表現ではなく、枠テンプレ＋定期予約不可を包含する
                 「週間スケジュール」（検分指摘・軽4）。 -->
            <section v-show="selectedManagementSection === 'weekly_schedule'" id="reservation-weekly-schedule-section">
                <WeeklyScheduleManager
                  ref="slotTemplateManagerRef"
                  :team-id="props.teamId"
                  :has-business-hours="reservationSettings?.hasBusinessHours ?? true"
                  @focus-business-hours="openBusinessHoursSection"
                />
            </section>

            <!-- ⑤例外日カレンダー（F03.4.5 §3.3・W2-1第二隊で実装完了） -->
            <section v-show="selectedManagementSection === 'exception_day'">
                <ScheduleExceptionPanel
                  :team-id="props.teamId"
                  @goto-list="activeTab = 1"
                  @goto-emergency-closure="activeTab = 3"
                  @goto-book="activeTab = 0"
                />
            </section>
          </div>

          <!-- 詳細設定（ADMIN と MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN だけ・既定 collapsed）-->
          <div v-show="selectedManagementSection === 'advanced'" class="mt-6">
            <Accordion v-model:value="advancedSettingsValue">
              <AccordionPanel value="advanced">
                <AccordionHeader>
                  <span class="text-sm font-medium text-surface-700 dark:text-surface-300">
                    {{ t('reservation.settings.advanced.title') }}
                  </span>
                </AccordionHeader>
                <AccordionContent>
                  <div class="space-y-4 p-2">
                    <!-- PUBLIC予約許可トグル -->
                    <div>
                      <p class="mb-2 text-xs font-semibold uppercase tracking-wide text-surface-500">
                        {{ t('reservation.settings.allow_public.section_label') }}
                      </p>
                      <ReservationPublicToggle
                        :team-id="props.teamId"
                        :disabled="!canManageReservation"
                        @changed="onPublicToggleChanged"
                      />
                    </div>

                    <Divider />

                    <!-- 予約ポリシー設定（承認モード・キャンセル期限・リマインド）-->
                    <div>
                      <p class="mb-3 text-xs font-semibold uppercase tracking-wide text-surface-500">
                        {{ t('reservation.settings.policy.section_label') }}
                      </p>
                      <ReservationPolicySettings
                        :team-id="props.teamId"
                        :disabled="!canManageReservation"
                        @changed="onPolicyChanged"
                      />
                    </div>

                    <Divider />

                    <!-- 予約不可枠（機能B）: 対象別・時間帯単位の予約不可 -->
                    <div>
                      <p class="mb-3 text-xs font-semibold uppercase tracking-wide text-surface-500">
                        {{ t('reservation.unavailability.section_label') }}
                      </p>
                      <ReservationUnavailabilityManager
                        :team-id="props.teamId"
                        :team-timezone="teamTimezone"
                        :disabled="!canManageReservation"
                      />
                    </div>

                    <Divider />

                    <!-- 予約通知メール宛先（機能D）: 予約成立時に通知するメール宛先の管理 -->
                    <div>
                      <p class="mb-3 text-xs font-semibold uppercase tracking-wide text-surface-500">
                        {{ t('reservation.notify_recipients.section_label') }}
                      </p>
                      <ReservationNotificationRecipientsManager
                        :team-id="props.teamId"
                        :disabled="!canManageReservation"
                      />
                    </div>

                    <Divider />

                    <!-- 枠（Slot）個別管理（F03.4.5 §3.2: SlotManager をここへ格下げ移設。
                         機能・APIは無変更。例外操作（臨時営業・当日枠・長尺枠）の正規手段として残す） -->
                    <div>
                      <p class="mb-3 text-xs font-semibold uppercase tracking-wide text-surface-500">
                        {{ t('reservation.slot_manage.advanced_label') }}
                      </p>
                      <SlotManager :team-id="props.teamId" />
                    </div>
                  </div>
                </AccordionContent>
              </AccordionPanel>
            </Accordion>
          </div>
          </template>

          <!-- MANAGE_RESERVATIONS を持たない DEPUTY_ADMIN: 呼び方の設定のみ（ライン/メニュー/営業時間等は非表示）。
               タブラベルは「{resourceName}の管理」だが呼び方しか変えられないため、その理由と権限の付け方を明示する。 -->
          <template v-else>
            <div class="space-y-3">
              <p class="text-sm text-surface-600 dark:text-surface-300" data-testid="reservation-deputy-hint">
                {{ t('reservation.resource_name.deputy_hint') }}
              </p>
              <ReservationResourceNameSettings
                :team-id="props.teamId"
                :disabled="!isResourceNameOnlyView"
                @changed="onResourceNameChanged"
              />
            </div>
          </template>
        </TabPanel>

        <TabPanel v-if="isManagementView" :value="3">
          <EmergencyClosureForm :team-id="props.teamId" />
        </TabPanel>
      </TabPanels>
    </Tabs>

    <ReservationForm
      v-model:visible="showBookDialog"
      :team-id="props.teamId"
      :slot-id="selectedSlot.slotId"
      :line-id="selectedSlot.lineId"
      :line-name="selectedSlot.lineName"
      :date="selectedSlot.date"
      :start-time="selectedSlot.startTime"
      :end-time="selectedSlot.endTime"
      @reserved="onReserved"
    />

    <TeamReservationGuideModal
      v-model:visible="showGuide"
      :team-id="props.teamId"
      :can-manage-reservation="isManagementView"
      :active-tab="activeTab"
      :management-section="managementGuideSection"
    />
  </div>
</template>
