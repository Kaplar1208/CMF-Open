/**
 * Native Bluetooth transport for the Capacitor Android app. Android's WebView has no Web
 * Bluetooth, so GATT goes through @capacitor-community/bluetooth-le instead. The protocol
 * on top (Session) is the same one the browser uses.
 */
import { BleClient } from '@capacitor-community/bluetooth-le'
import { Capacitor } from '@capacitor/core'
import type { Channel, NotifyHandler, Transport } from './types'
import { CHANNEL_SERVICE, NAME_PREFIX, NOTIFY, SERVICES, WRITE } from './uuids'

// Same safe frame size as the Web Bluetooth transport; raised if the link negotiated more.
const MIN_MTU = 185

export const nativeBleAvailable = () => Capacitor.isNativePlatform()

/** True for the error the plugin throws when the user closes the device picker. */
export const isPickerCancel = (e: unknown) => /cancel/i.test((e as Error)?.message ?? '')

const toBytes = (v: DataView) => new Uint8Array(v.buffer.slice(v.byteOffset, v.byteOffset + v.byteLength))

export class NativeBleTransport implements Transport {
  mtu = MIN_MTU
  onDisconnect?: () => void
  private handler: NotifyHandler | null = null
  private queue: Promise<unknown> = Promise.resolve()
  private connected = false
  readonly id: string
  readonly name: string

  constructor(deviceId: string, name?: string) {
    this.id = deviceId
    this.name = name ?? 'CMF Watch'
  }

  static async request(): Promise<NativeBleTransport> {
    await BleClient.initialize({ androidNeverForLocation: true })
    const device = await BleClient.requestDevice({
      namePrefix: NAME_PREFIX,
      optionalServices: Object.values(SERVICES),
    })
    return new NativeBleTransport(device.deviceId, device.name)
  }

  setNotifyHandler(handler: NotifyHandler) {
    this.handler = handler
  }

  async connect() {
    await BleClient.connect(this.id, () => {
      if (!this.connected) return
      this.connected = false
      this.onDisconnect?.()
    })
    this.connected = true
    try {
      const mtu = await BleClient.getMtu(this.id)
      // ATT header takes 3 bytes of the MTU.
      if (mtu - 3 > MIN_MTU) this.mtu = mtu - 3
    } catch {
      // Older stacks cannot report the MTU; the safe default works everywhere.
    }
    for (const channel of Object.keys(NOTIFY) as Channel[]) {
      try {
        await BleClient.startNotifications(this.id, CHANNEL_SERVICE[channel], NOTIFY[channel], (v) =>
          this.handler?.(channel, toBytes(v)),
        )
      } catch (e) {
        if (channel === 'command') {
          await this.disconnect()
          throw new Error(`This device does not expose the CMF command service (${(e as Error).message})`)
        }
      }
    }
  }

  async disconnect() {
    if (!this.connected) return
    this.connected = false
    await BleClient.disconnect(this.id).catch(() => undefined)
  }

  write(channel: Channel, data: Uint8Array): Promise<void> {
    const run = this.queue.then(() =>
      BleClient.writeWithoutResponse(
        this.id,
        CHANNEL_SERVICE[channel],
        WRITE[channel],
        new DataView(data.buffer, data.byteOffset, data.byteLength),
      ),
    )
    this.queue = run.catch(() => undefined)
    return run
  }
}
