/**
 * Keeps the Android app alive while a watch is connected: a foreground service holds a
 * partial wake lock and MainActivity stops the WebView from pausing JS in the background.
 * Every call is a no-op outside the native app.
 */
import { Capacitor, registerPlugin } from '@capacitor/core'

interface KeepAlivePlugin {
  start(): Promise<void>
  stop(): Promise<void>
  isRunning(): Promise<{ running: boolean }>
  requestBatteryExemption(): Promise<{ exempt: boolean }>
  requestNotificationPermission(): Promise<{ granted: boolean }>
}

const plugin = registerPlugin<KeepAlivePlugin>('KeepAlive')
const native = () => Capacitor.isNativePlatform()

export const KeepAlive = {
  start: async () => {
    if (native()) await plugin.start()
  },
  stop: async () => {
    if (native()) await plugin.stop()
  },
  isRunning: async () => (native() ? (await plugin.isRunning()).running : false),
  requestBatteryExemption: async () => (native() ? (await plugin.requestBatteryExemption()).exempt : false),
}
