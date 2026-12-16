import { describe, expect, it } from 'vitest'
import { isIpOrCidr, parseAllowedIps } from './ipAllowList'

describe('isIpOrCidr（CMP-261127-1814 許可IPの送信前チェック）', () => {
  it.each([
    '192.168.1.10', '0.0.0.0', '255.255.255.255', '10.0.0.0/24', '10.0.0.0/0', '10.0.0.0/32',
    '::1', '::', '2001:db8::', '2001:db8::/32', 'fe80::1/128', '2001:0db8:0000:0000:0000:ff00:0042:8329',
    '::ffff:192.0.2.1', '1:2:3:4:5:6:7::',
  ])('%s は受け付ける', (value) => {
    expect(isIpOrCidr(value)).toBe(true)
  })

  it.each([
    'signage.example.com', '256.1.1.1', '1.2.3', '1.2.3.4.5', '10.0.0.0/33', '10.0.0.0/', '10.0.0.0/-1',
    '2001:db8::/129', '2001:db8:::1', '1::2::3', '1:2:3:4:5:6:7:8:9', '12345::', 'gggg::1', '1.2.3.4/8/8', '',
  ])('%s は拒否する', (value) => {
    expect(isIpOrCidr(value)).toBe(false)
  })
})

describe('parseAllowedIps', () => {
  it('改行・カンマ区切りを分け、前後の空白と空行を除く', () => {
    expect(parseAllowedIps(' 192.168.1.10\n\n10.0.0.0/24 , ::1 ,\n')).toEqual(['192.168.1.10', '10.0.0.0/24', '::1'])
  })

  it('未入力は空配列（制限なし）', () => {
    expect(parseAllowedIps('  \n ')).toEqual([])
  })
})
