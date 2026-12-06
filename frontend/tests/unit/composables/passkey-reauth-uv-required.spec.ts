// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useBiometricGate } from '~/composables/wallet-group-show/useBiometricGate'

const api = vi.hoisted(() => vi.fn())
vi.mock('~/composables/useApi', () => ({ useApi: () => api }))

const b64url = (bytes: number[]) => btoa(String.fromCharCode(...bytes)).replace(/=+$/, '')

class FakePublicKeyCredential {
  rawId = new Uint8Array([1, 2, 3]).buffer
  constructor(public response: unknown) {}
}

const credentialsGet = vi.fn()

beforeEach(() => {
  api.mockReset()
  credentialsGet.mockReset()
  vi.stubGlobal('PublicKeyCredential', FakePublicKeyCredential)
  Object.defineProperty(window, 'PublicKeyCredential', { value: FakePublicKeyCredential, configurable: true })
  Object.defineProperty(navigator, 'credentials', { value: { get: credentialsGet }, configurable: true })
  api.mockImplementation(async (url: string) => {
    if (url.endsWith('/reauthenticate-begin')) {
      return { data: { challenge: b64url([9]), rpId: 'mannschaft.app', allowCredentials: [b64url([1])], userId: 1, timeout: 60000 } }
    }
    return { data: { verifiedUntil: '2026-12-01T00:00:00Z' } }
  })
  credentialsGet.mockResolvedValue(new FakePublicKeyCredential({
    authenticatorData: new Uint8Array(37).buffer,
    clientDataJSON: new Uint8Array([123, 125]).buffer,
    signature: new Uint8Array([4, 5]).buffer,
  }))
})

afterEach(() => vi.unstubAllGlobals())

describe('F18 の UV 必須再認証', () => {
  it('required の UV と POINTCARD_PRESENT 用途を明示して開始する', async () => {
    await useBiometricGate().verifyBiometric()

    expect(credentialsGet.mock.calls[0]![0].publicKey.userVerification).toBe('required')
    const begin = api.mock.calls.find(([url]) => String(url).endsWith('/reauthenticate-begin'))
    expect(begin![1]).toMatchObject({ method: 'POST', body: { purpose: 'POINTCARD_PRESENT' } })
  })

  it('NotAllowedError は UV 不可と誤分類しない', async () => {
    credentialsGet.mockRejectedValue(new DOMException('cancelled', 'NotAllowedError'))
    const gate = useBiometricGate()

    expect(await gate.verifyBiometric()).toBe(false)
    expect(gate.uvUnavailable.value).toBe(false)
  })

  it('開始 API の AUTH_024 は UV 不可と誤分類せず、WebAuthn を呼び出さない', async () => {
    api.mockRejectedValueOnce({ data: { error: { code: 'AUTH_024' } } })
    const gate = useBiometricGate()

    expect(await gate.verifyBiometric()).toBe(false)
    expect(gate.uvUnavailable.value).toBe(false)
    expect(credentialsGet).not.toHaveBeenCalled()
  })
})
