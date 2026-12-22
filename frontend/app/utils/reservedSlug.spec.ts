// @vitest-environment node
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import { RESERVED_SLUGS, isReservedSlug } from './reservedSlug'

/** BE SlugValidator.RESERVED_SLUGS（Set.of(...)）の文字列リテラルを抜き出す。 */
function readBackendReservedSlugs(): string[] {
  const src = readFileSync(
    resolve(process.cwd(), '../backend/src/main/java/com/mannschaft/app/common/util/SlugValidator.java'),
    'utf8',
  )
  const block = src.match(/RESERVED_SLUGS\s*=\s*Set\.of\(([\s\S]*?)\);/)
  expect(block, 'SlugValidator.RESERVED_SLUGS が見つからない').not.toBeNull()
  const body = (block?.[1] ?? '').replace(/\/\/.*$/gm, '')
  return [...body.matchAll(/"([^"]+)"/g)].map((m) => m[1] ?? '')
}

describe('reservedSlug（CMP-261010-1813）', () => {
  it('予約語を判定し、大文字小文字を区別しない', () => {
    expect(isReservedSlug('search')).toBe(true)
    expect(isReservedSlug('new')).toBe(true)
    expect(isReservedSlug('SEARCH')).toBe(true)
    expect(isReservedSlug('my-team')).toBe(false)
    expect(isReservedSlug('searching')).toBe(false)
  })

  it('BE SlugValidator.RESERVED_SLUGS と同じ集合を持つ', () => {
    expect([...RESERVED_SLUGS].sort()).toEqual(readBackendReservedSlugs().sort())
  })
})
