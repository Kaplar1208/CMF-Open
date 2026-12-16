import { describe, expect, it } from 'vitest'
import { decodeMusicButton } from './apps/buttons'

describe('decodeMusicButton', () => {
  it('decodes the two-byte payloads seen on a Watch 3 Pro', () => {
    expect(decodeMusicButton(Uint8Array.of(0x01, 0x00))).toBe('play')
    expect(decodeMusicButton(Uint8Array.of(0x02, 0x00))).toBe('prev')
    expect(decodeMusicButton(Uint8Array.of(0x02, 0x01))).toBe('next')
  })

  it('keeps the single-byte map the simulator uses', () => {
    expect(decodeMusicButton(Uint8Array.of(0x03))).toBe('next')
    expect(decodeMusicButton(Uint8Array.of(0x04))).toBe('prev')
  })

  it('reports unknown payloads raw', () => {
    expect(decodeMusicButton(Uint8Array.of(0x05, 0x07))).toBe('raw:0507')
    expect(decodeMusicButton(Uint8Array.of(0x09))).toBe('raw:09')
    expect(decodeMusicButton(new Uint8Array())).toBeNull()
  })
})
