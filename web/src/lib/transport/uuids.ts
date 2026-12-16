/** GATT layout of the CMF watch, shared by the Web Bluetooth and native transports. */
import type { Channel } from './types'

export const SERVICES = {
  command: '0000fff0-0000-1000-8000-00805f9b34fb',
  shell: '77d4e67c-2fe2-2334-0d35-9ccd078f529c',
  data: '02f00000-0000-0000-0000-00000000ffe0',
  firmware: '02f00000-0000-0000-0000-00000000fe00',
}

export const WRITE: Record<Channel, string> = {
  command: '0000fff2-0000-1000-8000-00805f9b34fb',
  shell: '77d4ff01-2fe2-2334-0d35-9ccd078f529c',
  data: '02f00000-0000-0000-0000-00000000ffe1',
}

export const NOTIFY: Record<Channel, string> = {
  command: '0000fff1-0000-1000-8000-00805f9b34fb',
  shell: '77d4ff02-2fe2-2334-0d35-9ccd078f529c',
  data: '02f00000-0000-0000-0000-00000000ffe2',
}

/** Service that holds each channel's write and notify characteristics. */
export const CHANNEL_SERVICE: Record<Channel, string> = {
  command: SERVICES.command,
  shell: SERVICES.shell,
  data: SERVICES.data,
}

export const NAME_PREFIX = 'CMF Watch'
