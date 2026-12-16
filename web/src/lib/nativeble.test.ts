import { beforeEach, describe, expect, it, vi } from 'vitest'

const ble = vi.hoisted(() => ({
  initialize: vi.fn(async () => {}),
  requestDevice: vi.fn(async () => ({ deviceId: 'AA:BB', name: 'CMF Watch 3 Pro-1234' })),
  connect: vi.fn(async (_id: string, _onDisconnect?: (id: string) => void) => {}),
  getMtu: vi.fn(async () => 247),
  startNotifications: vi.fn(async (_id: string, _s: string, _c: string, _cb: (v: DataView) => void) => {}),
  writeWithoutResponse: vi.fn(async (_id: string, _s: string, _c: string, _v: DataView) => {}),
  disconnect: vi.fn(async () => {}),
}))
const native = vi.hoisted(() => ({ value: true }))

vi.mock('@capacitor-community/bluetooth-le', () => ({ BleClient: ble }))
vi.mock('@capacitor/core', () => ({
  Capacitor: { isNativePlatform: () => native.value },
  registerPlugin: () => ({
    start: vi.fn(async () => {
      throw new Error('native plugin must not be called on web')
    }),
  }),
}))

import { KeepAlive } from './native/keepalive'
import { isPickerCancel, NativeBleTransport, nativeBleAvailable } from './transport/nativeble'
import { NOTIFY, SERVICES, WRITE } from './transport/uuids'

beforeEach(() => {
  vi.clearAllMocks()
  native.value = true
})

describe('NativeBleTransport', () => {
  it('requests a CMF watch and connects with notifications on every channel', async () => {
    const t = await NativeBleTransport.request()
    expect(ble.initialize).toHaveBeenCalledWith({ androidNeverForLocation: true })
    expect(ble.requestDevice).toHaveBeenCalledWith(expect.objectContaining({ namePrefix: 'CMF Watch' }))
    expect(t.id).toBe('AA:BB')
    expect(t.name).toBe('CMF Watch 3 Pro-1234')

    await t.connect()
    expect(t.mtu).toBe(244)
    const subscribed = ble.startNotifications.mock.calls.map((c) => [c[1], c[2]])
    expect(subscribed).toEqual([
      [SERVICES.command, NOTIFY.command],
      [SERVICES.shell, NOTIFY.shell],
      [SERVICES.data, NOTIFY.data],
    ])
  })

  it('dispatches notifications with their channel and exact bytes', async () => {
    const t = new NativeBleTransport('id')
    const got: [string, number[]][] = []
    t.setNotifyHandler((ch, data) => got.push([ch, [...data]]))
    await t.connect()
    const shellCb = ble.startNotifications.mock.calls[1][3]
    const buf = new Uint8Array([9, 1, 2, 3, 9]).buffer
    shellCb(new DataView(buf, 1, 3))
    expect(got).toEqual([['shell', [1, 2, 3]]])
  })

  it('writes in order to the right characteristic', async () => {
    const order: number[] = []
    ble.writeWithoutResponse.mockImplementation(async (_id, _s, _c, v) => {
      await new Promise((r) => setTimeout(r, v.getUint8(0) === 1 ? 10 : 0))
      order.push(v.getUint8(0))
    })
    const t = new NativeBleTransport('id')
    await Promise.all([t.write('command', new Uint8Array([1])), t.write('data', new Uint8Array([2]))])
    expect(order).toEqual([1, 2])
    expect(ble.writeWithoutResponse.mock.calls[0].slice(1, 3)).toEqual([SERVICES.command, WRITE.command])
    expect(ble.writeWithoutResponse.mock.calls[1].slice(1, 3)).toEqual([SERVICES.data, WRITE.data])
  })

  it('reports a watch-side disconnect but not its own', async () => {
    const t = new NativeBleTransport('id')
    const onDisconnect = vi.fn()
    t.onDisconnect = onDisconnect
    await t.connect()
    const linkLost = ble.connect.mock.calls[0][1]!
    linkLost('id')
    expect(onDisconnect).toHaveBeenCalledTimes(1)

    await t.connect()
    await t.disconnect()
    ble.connect.mock.calls[1][1]!('id')
    expect(onDisconnect).toHaveBeenCalledTimes(1)
  })

  it('fails clearly when the command service is missing', async () => {
    ble.startNotifications.mockRejectedValueOnce(new Error('no service'))
    await expect(new NativeBleTransport('id').connect()).rejects.toThrow(/command service/)
    expect(ble.disconnect).toHaveBeenCalled()
  })

  it('recognises a cancelled device picker', () => {
    expect(isPickerCancel(new Error('requestDevice cancelled.'))).toBe(true)
    expect(isPickerCancel(new Error('Bluetooth LE not available'))).toBe(false)
  })
})

describe('KeepAlive on web', () => {
  it('is a no-op outside the native app', async () => {
    native.value = false
    expect(nativeBleAvailable()).toBe(false)
    await expect(KeepAlive.start()).resolves.toBeUndefined()
    await expect(KeepAlive.isRunning()).resolves.toBe(false)
  })
})
