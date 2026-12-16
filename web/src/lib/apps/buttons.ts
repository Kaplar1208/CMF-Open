/**
 * Decodes the watch's MUSIC_BUTTON payload into a logical button.
 *
 * Verified on a CMF Watch 3 Pro (2026-12-15): the payload is two bytes, kind then
 * direction. `01 00` = play/pause (one toggle button), `02 00` = previous, `02 01` = next.
 * Single-byte payloads keep the old unconfirmed map (the simulator still sends those).
 */
import type { Button } from './manifest'

const LEGACY: Record<number, Button> = { 1: 'play', 2: 'pause', 3: 'next', 4: 'prev', 5: 'vol_up', 6: 'vol_down' }

const hex = (bytes: Uint8Array) => [...bytes].map((x) => x.toString(16).padStart(2, '0')).join('')

export function decodeMusicButton(payload: Uint8Array): Button | `raw:${string}` | null {
  if (!payload.length) return null
  if (payload.length === 1) return LEGACY[payload[0]] ?? `raw:${hex(payload)}`
  const [kind, dir] = payload
  if (kind === 0x01) return 'play'
  if (kind === 0x02 && dir === 0x00) return 'prev'
  if (kind === 0x02 && dir === 0x01) return 'next'
  return `raw:${hex(payload.subarray(0, 2))}`
}
