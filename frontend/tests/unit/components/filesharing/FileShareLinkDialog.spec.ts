import { describe, it, expect, beforeEach, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { useNuxtApp } from '#imports'
import DatePicker from 'primevue/datepicker'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'
import { setActivePinia, createPinia } from 'pinia'
import { useAuthStore } from '~/stores/useAuthStore'
import FileShareLinkDialog from '~/components/filesharing/FileShareLinkDialog.vue'
import type { SharedFile } from '~/types/filesharing'

/**
 * F05.5 (D) FileShareLinkDialog.vue ユニットテスト（Issue #2508 FEオフセット明示）。
 *
 * 背景: BE の CreateLinkRequest.expiresAt は LocalDateTime 宣言で、受信時オフセットを
 * 無視する非対称バグがある。以前は toLocalDateTime() で TZ オフセット無しの壁時計文字列を
 * 送っていたため、useDatetime().buildOffsetDateTimeStr へ差し替えた。
 *
 * 検証観点:
 *   FSL-001: onCreate は expiresAt にユーザーTZ（既定 Asia/Tokyo）のオフセット付き文字列を送る
 *   FSL-002: 非JST（America/Los_Angeles）ユーザーでもそのTZのオフセットが付く
 */

const mockGetFileLinks = vi.fn()
const mockCreateFileLink = vi.fn()
const mockDeleteFileLink = vi.fn()
vi.mock('~/composables/useFileSharingApi', () => ({
  useFileSharingApi: () => ({
    getFileLinks: mockGetFileLinks,
    createFileLink: mockCreateFileLink,
    deleteFileLink: mockDeleteFileLink,
  }),
}))

const mockShowSuccess = vi.fn()
const mockShowError = vi.fn()
vi.mock('~/composables/useNotification', () => ({
  useNotification: () => ({
    showSuccess: mockShowSuccess,
    showError: mockShowError,
  }),
}))

function buildFile(overrides: Partial<SharedFile> = {}): SharedFile {
  return {
    id: 42,
    folderId: 1,
    fileName: 'test.pdf',
    originalFileName: 'test.pdf',
    fileSize: 1024,
    mimeType: 'application/pdf',
    description: null,
    uploadedBy: { id: 1, displayName: 'テストユーザー' },
    versionCount: 1,
    currentVersionId: 1,
    tags: [],
    downloadCount: 0,
    createdAt: '2026-05-01T00:00:00+09:00',
    updatedAt: '2026-05-01T00:00:00+09:00',
    ...overrides,
  }
}

/** 指定タイムゾーンで非同期処理を実行する（Node は process.env.TZ の実行時変更を反映する）。 */
async function withSystemTz<T>(tz: string, fn: () => Promise<T>): Promise<T> {
  const original = process.env.TZ
  process.env.TZ = tz
  try {
    return await fn()
  } finally {
    process.env.TZ = original
  }
}

beforeEach(async () => {
  setActivePinia(createPinia())
  vi.clearAllMocks()
  // 訳文を ja で照合する（テスト環境のブラウザ言語検出に依存させない）
  await useNuxtApp().$i18n.setLocale('ja')
  mockGetFileLinks.mockResolvedValue({ data: [] })
})

describe('FileShareLinkDialog.vue', () => {
  it('手入力の有効期限が途中なら、旧期限で発行しない', async () => {
    applyDatePickerManualInputFix(DatePicker)
    mockCreateFileLink.mockResolvedValue({ data: {} })
    const wrapper = await mountSuspended(FileShareLinkDialog, {
      props: { file: buildFile(), visible: true },
    })
    try {
      const vm = wrapper.vm as unknown as { expiresAt: Date | null; onCreate: () => Promise<void> }
      const expires = new Date()
      expires.setDate(expires.getDate() + 4)
      expires.setHours(17, 30, 0, 0)
      vm.expiresAt = expires
      await flushPromises()
      const date = expires.toLocaleDateString('sv-SE').replaceAll('-', '/')
      const input = wrapper.getComponent(DatePicker).get('input')
      await input.setValue(`${date} 17:`)
      await input.trigger('blur')
      await vm.onCreate()
      expect(mockCreateFileLink).not.toHaveBeenCalled()
      expect(input.element.closest('[role="dialog"]')?.querySelector('[role="alert"]')).not.toBeNull()

      await input.setValue(`${date} 18:45`)
      await input.trigger('blur')
      await vm.onCreate()
      expect(mockCreateFileLink).toHaveBeenCalledTimes(1)
      expect(mockCreateFileLink.mock.calls[0]?.[1].expiresAt).toContain('T18:45:00')
    } finally {
      wrapper.unmount()
    }
  })


  it('FSL-001: onCreate は expiresAt にユーザーTZ（既定 Asia/Tokyo）のオフセット付き文字列を送る', async () => {
    await withSystemTz('Asia/Tokyo', async () => {
      mockCreateFileLink.mockResolvedValueOnce({ data: {} })
      const wrapper = await mountSuspended(FileShareLinkDialog, {
        props: { file: buildFile(), visible: true },
      })
      const vm = wrapper.vm as unknown as {
        expiresAt: Date | null
        onCreate: () => Promise<void>
      }
      vm.expiresAt = new Date(2026, 5, 10, 15, 0, 0) // 2026-06-10 15:00 JST
      await wrapper.vm.$nextTick()
      await vm.onCreate()

      expect(mockCreateFileLink).toHaveBeenCalledTimes(1)
      const [fileIdArg, bodyArg] = mockCreateFileLink.mock.calls[0] as [number, Record<string, unknown>]
      expect(fileIdArg).toBe(42)
      expect(bodyArg.expiresAt).toBe('2026-06-10T15:00:00+09:00')
    })
  })

  it('FSL-002: 非JST（America/Los_Angeles）ユーザーでも expiresAt にそのTZのオフセットが付く', async () => {
    await withSystemTz('America/Los_Angeles', async () => {
      mockCreateFileLink.mockResolvedValueOnce({ data: {} })
      const wrapper = await mountSuspended(FileShareLinkDialog, {
        props: { file: buildFile(), visible: true },
      })
      // 注意: @pinia/nuxt はマウント時に独自の Pinia インスタンスを生成して
      // setActivePinia() し直すため、mountSuspended より前に useAuthStore().user を
      // セットしても、マウント後に上書きされて反映されない。必ずマウント後にセットする。
      useAuthStore().user = {
        id: 1,
        email: 'la-user@example.com',
        fullName: 'LA User',
        profileImageUrl: null,
        timezone: 'America/Los_Angeles',
      }
      const vm = wrapper.vm as unknown as {
        expiresAt: Date | null
        onCreate: () => Promise<void>
      }
      vm.expiresAt = new Date(2026, 5, 10, 15, 0, 0) // 2026-06-10 15:00 PDT
      await wrapper.vm.$nextTick()
      await vm.onCreate()

      const bodyArg = mockCreateFileLink.mock.calls[0]?.[1] as Record<string, unknown>
      expect(bodyArg.expiresAt).toBe('2026-06-10T15:00:00-07:00')
    })
  })

  it('FSL-003: 発行応答の平文は SecretIssuedDialog に1回だけ渡り、一覧の再取得には token が含まれない（CMP-260826-1457）', async () => {
    const plaintext = 'A'.repeat(43)
    mockCreateFileLink.mockResolvedValueOnce({ data: { id: 7, fileId: 42, token: plaintext } })
    mockGetFileLinks.mockResolvedValue({
      data: [{
        id: 7, fileId: 42, downloadAllowed: false, hasPassword: false, active: true,
        accessCount: 3, expiresAt: '2099-01-01T00:00:00+09:00', lastAccessedAt: null,
        createdAt: '2026-05-01T00:00:00+09:00',
      }],
    })
    const wrapper = await mountSuspended(FileShareLinkDialog, {
      props: { file: buildFile(), visible: true },
    })
    const vm = wrapper.vm as unknown as {
      expiresAt: Date | null
      onCreate: () => Promise<void>
      issuedUrl: string
      showIssuedDialog: boolean
      onIssuedVisibleChange: (open: boolean) => void
    }
    vm.expiresAt = new Date(2026, 5, 10, 15, 0, 0)
    await wrapper.vm.$nextTick()
    await vm.onCreate()

    expect(vm.showIssuedDialog).toBe(true)
    expect(vm.issuedUrl).toBe(`${window.location.origin}/shared/${plaintext}`)

    // 閉じたら平文はメモリから消える
    vm.onIssuedVisibleChange(false)
    expect(vm.issuedUrl).toBe('')

    // 一覧には URL・コピーを出さず、再発行・削除だけがある
    // 一覧のダイアログ本体（発行直後ダイアログとは別）には平文がどこにも出ない
    const listDialog = document.body.querySelector('[data-testid="file-share-link-dialog"]')
    expect(listDialog).not.toBeNull()
    expect(listDialog!.innerHTML).not.toContain(plaintext)
    expect(document.body.querySelector('[data-testid="share-link-reissue-7"]')).not.toBeNull()
  })

  it('FSL-004: 再発行は新リンクの発行に成功した後で旧リンクを削除する', async () => {
    mockCreateFileLink.mockResolvedValueOnce({ data: { id: 8, fileId: 42, token: 'B'.repeat(43) } })
    mockDeleteFileLink.mockResolvedValueOnce(undefined)
    const wrapper = await mountSuspended(FileShareLinkDialog, {
      props: { file: buildFile(), visible: true },
    })
    const vm = wrapper.vm as unknown as {
      expiresAt: Date | null
      onCreate: () => Promise<void>
      onReissue: (link: { id: number, downloadAllowed: boolean, expiresAt: string | null }) => void
    }
    vm.onReissue({ id: 7, downloadAllowed: true, expiresAt: null })
    vm.expiresAt = new Date(2026, 5, 10, 15, 0, 0)
    await wrapper.vm.$nextTick()
    await vm.onCreate()

    expect(mockCreateFileLink).toHaveBeenCalledTimes(1)
    expect((mockCreateFileLink.mock.calls[0]?.[1] as Record<string, unknown>).downloadAllowed).toBe(true)
    expect(mockDeleteFileLink).toHaveBeenCalledWith(42, 7)
    expect(mockCreateFileLink.mock.invocationCallOrder[0]).toBeLessThan(mockDeleteFileLink.mock.invocationCallOrder[0]!)
  })

  it('FSL-005: 新リンクの発行に失敗したときは旧リンクを削除しない', async () => {
    mockCreateFileLink.mockRejectedValueOnce(new Error('boom'))
    const wrapper = await mountSuspended(FileShareLinkDialog, {
      props: { file: buildFile(), visible: true },
    })
    const vm = wrapper.vm as unknown as {
      expiresAt: Date | null
      onCreate: () => Promise<void>
      onReissue: (link: { id: number, downloadAllowed: boolean, expiresAt: string | null }) => void
    }
    vm.onReissue({ id: 7, downloadAllowed: false, expiresAt: null })
    vm.expiresAt = new Date(2026, 5, 10, 15, 0, 0)
    await wrapper.vm.$nextTick()
    await vm.onCreate()

    expect(mockDeleteFileLink).not.toHaveBeenCalled()
  })

  it('FSL-006: 旧リンクの削除に失敗したら、成功トーストに続けて専用のエラー文言を出す', async () => {
    mockCreateFileLink.mockResolvedValueOnce({ data: { id: 8, fileId: 42, token: 'C'.repeat(43) } })
    mockDeleteFileLink.mockRejectedValueOnce(new Error('boom'))
    const wrapper = await mountSuspended(FileShareLinkDialog, {
      props: { file: buildFile(), visible: true },
    })
    const vm = wrapper.vm as unknown as {
      expiresAt: Date | null
      onCreate: () => Promise<void>
      onReissue: (link: { id: number, downloadAllowed: boolean, expiresAt: string | null }) => void
    }
    vm.onReissue({ id: 7, downloadAllowed: false, expiresAt: null })
    vm.expiresAt = new Date(2026, 5, 10, 15, 0, 0)
    await wrapper.vm.$nextTick()
    await vm.onCreate()

    // 生キーではなく ja の訳文で出す（ALIC-1: 以前はロケールにファイル名ラッパが無く生キーが渡っていた）
    expect(mockShowError).toHaveBeenCalledWith('新しいリンクは発行済みですが、旧リンクの削除に失敗しました。一覧から旧リンクを手動で削除してください。')
    expect(mockShowError).not.toHaveBeenCalledWith('失効に失敗しました')
    expect(mockShowError).not.toHaveBeenCalledWith(expect.stringContaining('file_sharing.'))
  })

  it('FSL-007: 再発行で旧期限が過去なら、期限欄を空にせず7日後前後を入れる', async () => {
    const wrapper = await mountSuspended(FileShareLinkDialog, {
      props: { file: buildFile(), visible: true },
    })
    const vm = wrapper.vm as unknown as {
      expiresAt: Date | null
      onReissue: (link: { id: number, downloadAllowed: boolean, expiresAt: string | null }) => void
    }
    vm.onReissue({ id: 7, downloadAllowed: false, expiresAt: '2020-01-01T00:00:00+09:00' })
    expect(vm.expiresAt).not.toBeNull()
    const days = (vm.expiresAt!.getTime() - Date.now()) / 86_400_000
    expect(days).toBeGreaterThan(6.9)
    expect(days).toBeLessThan(7.1)
  })

  it('FSL-008: 最初から開いた状態でマウントされても（FileBrowser の初回「公開リンク」押下）一覧を1回読み込む', async () => {
    // FileBrowser.vue は activeFile と showShareDialog を同じティックで立てるため、
    // v-if="activeFile" のダイアログは visible=true のままマウントされる（false→true の変化が無い）。
    mockGetFileLinks.mockResolvedValue({
      data: [{
        id: 9, fileId: 42, downloadAllowed: true, hasPassword: false, active: true,
        accessCount: 0, expiresAt: '2099-01-01T00:00:00+09:00', lastAccessedAt: null,
        createdAt: '2026-05-01T00:00:00+09:00',
      }],
    })
    await mountSuspended(FileShareLinkDialog, {
      props: { file: buildFile(), visible: true },
    })
    await flushPromises()
    expect(mockGetFileLinks).toHaveBeenCalledTimes(1)
    expect(mockGetFileLinks).toHaveBeenCalledWith(42)
    expect(document.body.querySelector('[data-testid="share-link-reissue-9"]')).not.toBeNull()
  })

  it('FSL-009: ダイアログの見出し・説明は ja の訳文で出て、file_sharing.* の生キーが残らない（ALIC-1）', async () => {
    await mountSuspended(FileShareLinkDialog, {
      props: { file: buildFile(), visible: true },
    })
    await flushPromises()
    const dialog = document.body.querySelector('[data-testid="file-share-link-dialog"]')
    expect(dialog).not.toBeNull()
    expect(dialog!.textContent).toContain('公開リンク')
    expect(dialog!.innerHTML).not.toContain('file_sharing.')
  })

  // CMP-261222-1959 AC-18: BE は中身を見られるが権限の無い在籍者に 403 を返し続ける（マスター裁定 Q2=A）。
  // 画面の「管理者のみ」の案内はこの 403 に結び付いているので、案内が変わらないことを固定する。
  it('FSL-010: 一覧の読み込みが 403 なら「管理者・副管理者のみ」の案内を出し、発行フォームを出さない（CMP-261222-1959）', async () => {
    mockGetFileLinks.mockRejectedValue({ response: { status: 403 } })
    await mountSuspended(FileShareLinkDialog, {
      props: { file: buildFile(), visible: true },
    })
    await flushPromises()
    const dialog = document.body.querySelector('[data-testid="file-share-link-dialog"]')
    expect(dialog).not.toBeNull()
    expect(dialog!.textContent).toContain('公開リンクの発行・管理は管理者・副管理者のみ可能です。')
    expect(mockShowError).not.toHaveBeenCalled()
  })

  it('FSL-011: 発行が 403 なら「管理者・副管理者のみ」をエラー通知で出す（CMP-261222-1959）', async () => {
    mockCreateFileLink.mockRejectedValue({ response: { status: 403 } })
    const wrapper = await mountSuspended(FileShareLinkDialog, {
      props: { file: buildFile(), visible: true },
    })
    try {
      const vm = wrapper.vm as unknown as { expiresAt: Date | null; onCreate: () => Promise<void> }
      const expires = new Date()
      expires.setDate(expires.getDate() + 3)
      vm.expiresAt = expires
      await vm.onCreate()
      await flushPromises()
      expect(mockShowError).toHaveBeenCalledWith('公開リンクの発行・管理は管理者・副管理者のみ可能です。')
    } finally {
      wrapper.unmount()
    }
  })

  it('FSL-012: 一覧の読み込みが 404（中身を見られない者の存在秘匿）なら案内を出さず、読み込み失敗の通知だけを出す（CMP-261222-1959）', async () => {
    mockGetFileLinks.mockRejectedValue({ response: { status: 404 } })
    await mountSuspended(FileShareLinkDialog, {
      props: { file: buildFile(), visible: true },
    })
    await flushPromises()
    const dialog = document.body.querySelector('[data-testid="file-share-link-dialog"]')
    expect(dialog!.textContent).not.toContain('公開リンクの発行・管理は管理者・副管理者のみ可能です。')
    expect(mockShowError).toHaveBeenCalledTimes(1)
    expect(mockShowError.mock.calls[0]?.[0]).not.toBe('公開リンクの発行・管理は管理者・副管理者のみ可能です。')
  })
})
