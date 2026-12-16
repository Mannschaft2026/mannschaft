// @vitest-environment node
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { PASSKEY_REGISTRATION_INTERRUPTED, useWebAuthnRegister } from './useWebAuthnRegister'

const api = vi.hoisted(() => ({
  beginWebAuthnRegister: vi.fn(),
  completeWebAuthnRegister: vi.fn(),
}))
vi.mock('./useAuthApi', () => ({ useAuthApi: () => api }))

class TestCredential {
  readonly rawId = new Uint8Array([1]).buffer
  readonly response = {
    attestationObject: new Uint8Array([2]).buffer,
    clientDataJSON: new Uint8Array([3]).buffer,
    getPublicKey: () => new Uint8Array([4]).buffer,
  }
}

const createCredential = vi.fn()

beforeEach(() => {
  vi.resetAllMocks()
  vi.stubGlobal('window', { PublicKeyCredential: TestCredential })
  vi.stubGlobal('PublicKeyCredential', TestCredential)
  vi.stubGlobal('navigator', { credentials: { create: createCredential } })
  api.beginWebAuthnRegister.mockResolvedValue({
    data: { challenge: 'AQ', rpId: 'example.test', rpName: 'Mannschaft', userId: 1, userDisplayName: '検証' },
  })
})

afterEach(() => {
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

describe('パスキー登録での端末認証', () => {
  it.each(['NotAllowedError', 'AbortError'])('%s で中断後、登録ボタンから通信を挟まずに再試行する', async (name) => {
    const registration = useWebAuthnRegister()
    expect(await registration.prepareRegistration()).toBe(true)
    expect(createCredential).not.toHaveBeenCalled()
    createCredential
      .mockRejectedValueOnce(new DOMException('中断', name))
      .mockResolvedValueOnce(new TestCredential())

    const first = registration.registerPasskey('iPad')
    expect(createCredential).toHaveBeenCalledTimes(1)
    expect(await first).toBe(false)
    expect(registration.error.value).toBe(PASSKEY_REGISTRATION_INTERRUPTED)
    expect(registration.isRegistering.value).toBe(false)
    expect(api.completeWebAuthnRegister).not.toHaveBeenCalled()

    const retry = registration.registerPasskey('iPad')
    expect(createCredential).toHaveBeenCalledTimes(2)
    expect(createCredential.mock.calls[1]).toEqual(createCredential.mock.calls[0])
    expect(await retry).toBe(true)
    expect(api.beginWebAuthnRegister).toHaveBeenCalledTimes(1)
    expect(api.completeWebAuthnRegister).toHaveBeenCalledExactlyOnceWith(
      expect.objectContaining({ deviceName: 'iPad' }),
    )
  })

  it('準備したチャレンジが期限切れなら端末認証を開かず本人確認に戻す', async () => {
    vi.useFakeTimers()
    const registration = useWebAuthnRegister()
    await registration.prepareRegistration()
    vi.advanceTimersByTime(5 * 60 * 1000)

    expect(await registration.registerPasskey()).toBe(false)
    expect(registration.errorCode.value).toBe('AUTH_087')
    expect(registration.createdOnDevice.value).toBe(false)
    expect(createCredential).not.toHaveBeenCalled()
  })

  it('端末で作成後に完了APIが期限切れを返した場合は端末に残り得ることを伝える', async () => {
    const registration = useWebAuthnRegister()
    await registration.prepareRegistration()
    createCredential.mockResolvedValue(new TestCredential())
    api.completeWebAuthnRegister.mockRejectedValue({
      response: { status: 403 },
      data: { error: { code: 'AUTH_087' } },
    })

    expect(await registration.registerPasskey()).toBe(false)
    expect(registration.errorCode.value).toBe('AUTH_087')
    expect(registration.createdOnDevice.value).toBe(true)
  })
})
