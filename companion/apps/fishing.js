// Pesca: selector de señuelos y registro de capturas desde la pantalla de música del reloj.
// Port a JS de custom/fishing/fishing_app.py (+ weather.py y storage.py) para CMF Companion.
//   next/prev -> cambia de señuelo · play/pause -> registra una captura
// Línea 1: "<señuelo> | <capturas de hoy>"; línea 2: "1013 hPa↑ | 12 km/h" (Open-Meteo).
// Las capturas se guardan en watch.storage y, si hay URL y key de Supabase, se suben a la
// tabla `catches` (las pendientes se reintentan en cada tick).
export const manifest = {
  id: 'fishing',
  name: 'Pesca',
  version: '1.0.0',
  author: 'cmf-companion',
  icon: '🎣',
  description: 'Selector de señuelos y registro de capturas con presión, viento y luna.',
  tickInterval: 60,
  permissions: ['network'],
  tags: ['outdoors'],
  buttons: { next: 'Señuelo siguiente', prev: 'Señuelo anterior', play: 'Registrar captura', pause: 'Registrar captura' },
  settings: [
    {
      key: 'lures',
      label: 'Señuelos (uno por línea)',
      type: 'textarea',
      default: 'Senko Negro/Rojo (Texas)\nSenko Verde (Wacky)\nJig\nCrankbait',
    },
    { key: 'lat', label: 'Latitud', type: 'number', default: 0, help: 'Del lugar de pesca, en grados (p. ej. 19.43)' },
    { key: 'lon', label: 'Longitud', type: 'number', default: 0, help: 'En grados, negativa al oeste (p. ej. -99.13)' },
    { key: 'refreshMin', label: 'Actualizar clima cada (min)', type: 'number', default: 15 },
    { key: 'supabaseUrl', label: 'Supabase URL (opcional)', type: 'text', default: '' },
    { key: 'supabaseKey', label: 'Supabase key (opcional)', type: 'text', default: '' },
  ],
}

const MUSIC_MAX = 64
const TITLE_MAX = 20
const BODY_MAX = 128
const KEEP_SYNCED = 500 // capturas ya subidas que se conservan en el teléfono
const enc = new TextEncoder()

/** Corta a `max` bytes UTF-8 sin partir caracteres, con "…" si sobra. */
export function fit(text, max) {
  text = String(text)
  if (max <= 0) return ''
  if (enc.encode(text).length <= max) return text
  const budget = max >= 3 ? max - 3 : max
  let out = ''
  let used = 0
  for (const ch of text) {
    const b = enc.encode(ch).length
    if (used + b > budget) break
    out += ch
    used += b
  }
  return max >= 3 ? out + '…' : out
}

// ---- clima (weather.py) -----------------------------------------------------------------
const SYNODIC = 29.530588853
const REF_NEW_MOON = Date.UTC(2000, 0, 6, 18, 14)
const CARDINALS = ['N', 'NE', 'E', 'SE', 'S', 'SO', 'O', 'NO']

export function pressureTrend(delta) {
  if (delta > 0.5) return ['up', '↑']
  if (delta < -0.5) return ['down', '↓']
  return ['steady', '→']
}

export function cardinal(deg) {
  return CARDINALS[Math.floor((((deg % 360) + 360) % 360 + 22.5) / 45) % 8]
}

export function moonPhase(ms = Date.now()) {
  const days = (ms - REF_NEW_MOON) / 86400000
  const phase = (((days % SYNODIC) + SYNODIC) % SYNODIC) / SYNODIC
  const pct = Math.round(((1 - Math.cos(2 * Math.PI * phase)) / 2) * 100)
  let name
  if (phase < 0.0625 || phase >= 0.9375) name = 'Nueva'
  else if (phase < 0.4375) name = 'Creciente'
  else if (phase < 0.5625) name = 'Llena'
  else name = 'Menguante'
  return [pct, name]
}

const round1 = (x) => Math.round(x * 10) / 10

export function parseOpenMeteo(payload, now = Date.now()) {
  const c = payload.current
  const pressure = Number(c.pressure_msl)
  const wind = Number(c.wind_speed_10m)
  const dir = Number(c.wind_direction_10m)
  const temp = Number(c.temperature_2m)
  if (![pressure, wind, dir, temp].every(Number.isFinite)) throw new Error('respuesta de Open-Meteo incompleta')
  const hourly = ((payload.hourly && payload.hourly.pressure_msl) || []).filter((p) => p !== null && p !== undefined)
  const delta = hourly.length ? pressure - Number(hourly[0]) : 0
  const [trend, arrow] = pressureTrend(delta)
  const [moonPct, moonName] = moonPhase(now)
  return {
    pressure_hpa: round1(pressure),
    pressure_trend: trend,
    trend_arrow: arrow,
    wind_kmh: round1(wind),
    wind_dir_deg: round1(dir),
    wind_cardinal: cardinal(dir),
    temp_c: round1(temp),
    moon_pct: moonPct,
    moon_name: moonName,
    fetched_at: isoLocal(now),
    stale: false,
  }
}

async function fetchWeather(lat, lon) {
  const q = [
    `latitude=${lat}`,
    `longitude=${lon}`,
    'current=temperature_2m,wind_speed_10m,wind_direction_10m,pressure_msl',
    'hourly=pressure_msl',
    'past_hours=3',
    'forecast_hours=1',
    'timezone=auto',
    'wind_speed_unit=kmh',
  ].join('&')
  const r = await fetch(`https://api.open-meteo.com/v1/forecast?${q}`)
  if (!r.ok) throw new Error(`Open-Meteo HTTP ${r.status}`)
  return parseOpenMeteo(await r.json())
}

// ---- capturas (storage.py) --------------------------------------------------------------
const pad = (n) => String(n).padStart(2, '0')

/** "2026-12-16T08:30:00-06:00": hora local con su desfase, como isoformat() de Python. */
export function isoLocal(ms = Date.now()) {
  const d = new Date(ms)
  const off = -d.getTimezoneOffset()
  const sign = off >= 0 ? '+' : '-'
  const a = Math.abs(off)
  return (
    `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}` +
    `T${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}` +
    `${sign}${pad(Math.floor(a / 60))}:${pad(a % 60)}`
  )
}

function uuid() {
  const h = [...Array(32)].map(() => Math.floor(Math.random() * 16).toString(16))
  h[12] = '4'
  h[16] = ((parseInt(h[16], 16) & 3) | 8).toString(16)
  const s = h.join('')
  return `${s.slice(0, 8)}-${s.slice(8, 12)}-${s.slice(12, 16)}-${s.slice(16, 20)}-${s.slice(20)}`
}

export function makeCatch(lure, lat, lon, w, ms = Date.now()) {
  w = w || {}
  const moon = w.moon_name != null && w.moon_pct != null ? `${w.moon_name} ${w.moon_pct}%` : null
  return {
    id: uuid(),
    timestamp: isoLocal(ms),
    lure,
    lat,
    lon,
    pressure_hpa: w.pressure_hpa ?? null,
    pressure_trend: w.pressure_trend ?? null,
    wind_kmh: w.wind_kmh ?? null,
    temp_c: w.temp_c ?? null,
    moon_phase: moon,
    synced: false,
  }
}

export function countToday(catches, ms = Date.now()) {
  const today = isoLocal(ms).slice(0, 10)
  return catches.filter((c) => String(c.timestamp || '').slice(0, 10) === today).length
}

// ---- estado de la app -------------------------------------------------------------------
let lures = []
let idx = 0
let weather = null
let lastFetch = 0

const num = (v) => (Number.isFinite(Number(v)) ? Number(v) : 0)
const place = (watch) => [num(watch.settings.lat), num(watch.settings.lon)]
const hasPlace = (watch) => place(watch).some((x) => x !== 0)
const catches = (watch) => watch.storage.get('catches', [])

export function lines(lure, today, w, placeSet = true) {
  const suffix = ` | ${today}`
  const l1 = fit(`${fit(lure, MUSIC_MAX - enc.encode(suffix).length)}${suffix}`, MUSIC_MAX)
  let l2
  if (w) l2 = `${Math.round(w.pressure_hpa)} hPa${w.trend_arrow || '→'} | ${Math.round(w.wind_kmh)} km/h`
  else l2 = placeSet ? 'Clima sin datos' : 'Configura lat/lon'
  return [l1, fit(l2, MUSIC_MAX)]
}

async function render(watch) {
  const today = countToday(catches(watch))
  const [l1, l2] = lines(lures[idx], today, weather, hasPlace(watch))
  // Datos para la carátula de pesca (companion/faces/js/fishing.js). Solo existe en CMF Companion.
  if (typeof watch.publish === 'function') {
    watch.publish('state', { lure: lures[idx], today, weather, placeSet: hasPlace(watch) })
  }
  await watch.status(l1, l2)
  if (weather) {
    await watch.ticker(`${Math.round(weather.pressure_hpa)} hPa${weather.trend_arrow} ${weather.wind_cardinal}`, weather.temp_c)
  }
}

async function refreshWeather(watch) {
  lastFetch = Date.now()
  if (!hasPlace(watch)) return
  try {
    const [lat, lon] = place(watch)
    weather = await fetchWeather(lat, lon)
    watch.storage.set('weather', weather)
    await render(watch)
  } catch (e) {
    watch.log(`clima: ${e.message}; uso la caché`)
  }
}

async function sync(watch) {
  const url = String(watch.settings.supabaseUrl || '').trim().replace(/\/+$/, '')
  const key = String(watch.settings.supabaseKey || '').trim()
  if (!url || !key) return
  const all = catches(watch)
  const todo = all.filter((c) => !c.synced)
  if (!todo.length) return
  try {
    const r = await fetch(`${url}/rest/v1/catches`, {
      method: 'POST',
      headers: {
        apikey: key,
        Authorization: `Bearer ${key}`,
        'Content-Type': 'application/json',
        Prefer: 'return=minimal',
      },
      body: JSON.stringify(todo.map(({ synced, ...rest }) => rest)),
    })
    if (!r.ok) throw new Error(`HTTP ${r.status}`)
    // Releer: pudo entrar otra captura mientras esperábamos la red.
    const ids = new Set(todo.map((c) => c.id))
    const now = catches(watch).map((c) => (ids.has(c.id) ? { ...c, synced: true } : c))
    const synced = now.filter((c) => c.synced)
    const keep = new Set(synced.slice(Math.max(0, synced.length - KEEP_SYNCED)).map((c) => c.id))
    watch.storage.set('catches', now.filter((c) => !c.synced || keep.has(c.id)))
    watch.log(`Supabase: ${todo.length} capturas subidas`)
  } catch (e) {
    watch.log(`Supabase: sincronización diferida (${e.message})`)
  }
}

export default {
  async start(watch) {
    lures = String(watch.settings.lures || '')
      .split('\n')
      .map((s) => s.trim())
      .filter(Boolean)
    if (!lures.length) lures = ['Señuelo']
    idx = Math.min(Math.max(0, watch.storage.get('lureIdx', 0)), lures.length - 1)
    const cached = watch.storage.get('weather', null)
    weather = cached ? { ...cached, stale: true } : null
    await render(watch)
    await refreshWeather(watch)
    await sync(watch)
  },

  async onButton(watch, button) {
    if (button === 'next' || button === 'prev') {
      idx = (idx + (button === 'next' ? 1 : lures.length - 1)) % lures.length
      watch.storage.set('lureIdx', idx)
      await render(watch)
    } else if (button === 'play' || button === 'pause') {
      const [lat, lon] = place(watch)
      const c = makeCatch(lures[idx], lat, lon, weather)
      const all = catches(watch)
      all.push(c)
      watch.storage.set('catches', all)
      const n = countToday(all)
      await watch.card(fit(`Captura #${n}`, TITLE_MAX), fit(`Captura #${n} guardada (${c.lure})`, BODY_MAX))
      await render(watch)
      await sync(watch)
    }
  },

  async tick(watch) {
    const every = Math.max(1, num(watch.settings.refreshMin) || 15) * 60000
    if (Date.now() - lastFetch >= every) await refreshWeather(watch)
    // El día cambia a medianoche: el contador de hoy se recalcula al dibujar.
    await render(watch)
    await sync(watch)
  },
}
