// Alive test: measures whether this app keeps running while the phone screen is off.
// Ticks every 30 s and records the largest gap between ticks; a gap over 75 s counts as a
// pause. Every button press is counted (raw:XX codes too) to map the watch's buttons.
export const manifest = {
  id: 'alive-test',
  name: 'Alive test',
  version: '0.1.0',
  author: 'cmf-companion-spike',
  icon: '🫀',
  description: 'Background reliability probe: tick gaps, pauses and button codes.',
  tickInterval: 30,
  tags: ['developer'],
  buttons: { play: 'Summary card', pause: 'Summary card', next: 'Count press', prev: 'Count press' },
  settings: [{ key: 'reset', label: 'Reset counters on start', type: 'boolean', default: true }],
}

const PAUSE_S = 75
const enc = new TextEncoder()

// Cut a string to at most `max` UTF-8 bytes without splitting a character.
function fit(text, max) {
  if (enc.encode(text).length <= max) return text
  let out = ''
  for (const ch of text) {
    if (enc.encode(out + ch + '…').length > max) break
    out += ch
  }
  return out + '…'
}

function load(watch) {
  return watch.storage.get('state', null)
}

function save(watch, s) {
  watch.storage.set('state', s)
}

function fresh() {
  const now = Date.now()
  return { startedAt: now, lastTick: now, ticks: 0, maxGap: 0, pauses: 0, presses: {}, lastButton: '-' }
}

function minutes(s) {
  return Math.floor((Date.now() - s.startedAt) / 60000)
}

async function render(watch, s) {
  const n = s.presses[s.lastButton] ?? 0
  await watch.status(
    fit(`${s.lastButton} #${n}`, 64),
    fit(`${minutes(s)} min · ticks ${s.ticks} · pausas ${s.pauses}`, 64),
  )
}

export default {
  async start(watch) {
    let s = load(watch)
    if (!s || watch.settings.reset) s = fresh()
    // Time spent stopped must not count as a pause.
    s.lastTick = Date.now()
    save(watch, s)
    await render(watch, s)
  },

  async tick(watch) {
    const s = load(watch) ?? fresh()
    const now = Date.now()
    const gap = Math.round((now - s.lastTick) / 1000)
    s.lastTick = now
    s.ticks += 1
    if (gap > s.maxGap) s.maxGap = gap
    if (gap > PAUSE_S) {
      s.pauses += 1
      watch.log(`pause: ${gap}s between ticks`)
    }
    save(watch, s)
    await render(watch, s)
  },

  async onButton(watch, button) {
    const s = load(watch) ?? fresh()
    s.presses[button] = (s.presses[button] ?? 0) + 1
    s.lastButton = button
    save(watch, s)
    watch.log(`button ${button}`)
    await render(watch, s)
    if (button === 'play' || button === 'pause') {
      const counts = Object.entries(s.presses)
        .map(([b, c]) => `${b}:${c}`)
        .join(' ')
      await watch.card(
        fit('Alive test', 20),
        fit(`${minutes(s)} min, hueco max ${s.maxGap}s, pausas ${s.pauses}. ${counts}`, 128),
      )
    }
  },
}
