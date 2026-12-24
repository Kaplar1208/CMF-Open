// Pesca: selector de señuelos y registro de capturas desde la pantalla de música del reloj.
// Port a JS de custom/fishing/fishing_app.py (+ weather.py y storage.py) para CMF Companion.
//   next/prev -> cambia de señuelo · play/pause -> registra una captura
// Línea 1: "<señuelo> | <capturas de hoy>"; línea 2: "1013 hPa↑ | 12 km/h" (Open-Meteo).
// Con la dirección y el token de OpenFishing, los señuelos salen de su inventario (GET
// /api/v1/lures) y se guarda una copia para cuando no hay señal; la lista del teléfono es el respaldo.
// Con OpenFishing, las capturas se suben a su receptor (companion/server/openfishing_watch.py).
// Las capturas se guardan en watch.storage y, si no hay OpenFishing pero sí URL y key de Supabase, se suben a la
// tabla `catches` (las pendientes se reintentan en cada tick).
// Con «Ubicación automática» el clima es el del sitio donde está el teléfono (watch.location(),
// extensión de CMF Companion); si no hay ubicación, usa la latitud y longitud de los ajustes.
// La carátula de pesca recibe además una lectura táctica del clima: tendencia de presión en
// palabras, ventana horaria (dorada, día, noche), nivel de actividad, una táctica sugerida y
// la tabla solunar (periodos mayores y menores según la luna, calculados en el teléfono).
export const manifest = {
  id: 'fishing',
  name: 'Pesca',
  version: '1.9.0',
  author: 'cmf-companion',
  icon: '🎣',
  description: 'Selector de señuelos y registro de capturas con presión, viento y luna.',
  tickInterval: 60,
  permissions: ['network', 'location'],
  tags: ['outdoors'],
  buttons: { next: 'Señuelo siguiente', prev: 'Señuelo anterior', play: 'Registrar captura', pause: 'Registrar captura' },
  // Extensión de CMF Companion: el teléfono lista las capturas y deja borrar cada una.
  records: [{
    key: 'catches',
    label: 'Capturas',
    title: 'lure',
    detail: ['{rig}', '{timestamp}', '{pressure_hpa} hPa', '{temp_c}°C', '{solunar_window}', '{synced}'],
    labels: { major: 'ventana mayor', minor: 'ventana menor', none: '', true: '', false: 'sin subir' },
  }],
  settings: [
    {
      key: 'lures',
      label: 'Señuelos',
      type: 'list',
      select: 'lure',
      help: 'Marca el que estás usando; nombres cortos se leen mejor en el reloj. Con OpenFishing conectado, esta lista es solo el respaldo',
      default: 'Senko Negro/Rojo (Texas)\nSenko Verde (Wacky)\nJig\nCrankbait',
    },
    { key: 'lure', label: 'Señuelo actual', type: 'number', default: 0 },
    { key: 'stayPut', label: 'Modo fijo en el spot', type: 'boolean', default: false, help: 'La táctica dice cómo trabajar el agua, no a qué orilla ir' },
    { key: 'autoLocation', label: 'Ubicación automática', type: 'boolean', default: true, help: 'El clima del sitio donde está el teléfono' },
    { key: 'lat', label: 'Latitud', type: 'number', default: 0, help: 'Si no hay ubicación automática; en grados (p. ej. 19.43)' },
    { key: 'lon', label: 'Longitud', type: 'number', default: 0, help: 'En grados, negativa al oeste (p. ej. -99.13)' },
    { key: 'refreshMin', label: 'Actualizar clima cada (min)', type: 'number', default: 15 },
    { key: 'ofUrl', label: 'OpenFishing: dirección (opcional)', type: 'text', default: '', help: 'https://… tal como la abres en el navegador' },
    { key: 'ofToken', label: 'OpenFishing: token de API', type: 'text', default: '', help: 'En OpenFishing: Settings → My Account' },
    { key: 'ofFavs', label: 'OpenFishing: solo favoritos', type: 'boolean', default: true, help: 'Si no has marcado ninguno, salen todos' },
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

/** Tendencia de presión en 3 h, en cinco niveles: [trend, etiqueta]. */
export function pressureTrend5(delta3h) {
  if (delta3h <= -2.5) return ['down_fast', 'Caída brusca']
  if (delta3h <= -0.6) return ['down_mild', 'Baja leve']
  if (delta3h < 0.6) return ['steady', 'Estable']
  if (delta3h < 2.5) return ['up_mild', 'Sube leve']
  return ['up_fast', 'Sube fuerte']
}

/** "2026-12-16T07:05" en la hora local del sitio (desfase en segundos) → ms epoch. */
export function localIsoToMs(iso, offsetSec) {
  const m = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})/.exec(String(iso || ''))
  if (!m) return null
  return Date.UTC(+m[1], +m[2] - 1, +m[3], +m[4], +m[5]) - (Number(offsetSec) || 0) * 1000
}

const hhmm = (iso) => (/T(\d{2}:\d{2})/.exec(String(iso || '')) || [])[1] || null

const HOUR = 3600000
const DAY = 24 * HOUR

/**
 * Ventana horaria: 'golden' (30 min antes a 90 min después del amanecer, o 90 min antes a
 * 30 min después del atardecer), 'day' o 'night'. Sin amanecer/atardecer usa 06:30 y 18:30 locales.
 */
export function timeWindow(now, sunriseMs, sunsetMs) {
  let rise = sunriseMs
  let set = sunsetMs
  if (!Number.isFinite(rise) || !Number.isFinite(set) || set <= rise) {
    const d = new Date(now)
    rise = new Date(d.getFullYear(), d.getMonth(), d.getDate(), 6, 30).getTime()
    set = new Date(d.getFullYear(), d.getMonth(), d.getDate(), 18, 30).getTime()
  } else {
    // Los datos son de un día: llevarlos al día de `now`.
    const k = Math.round((now - (rise + set) / 2) / DAY)
    rise += k * DAY
    set += k * DAY
  }
  const min = 60000
  if ((now >= rise - 30 * min && now <= rise + 90 * min) || (now >= set - 90 * min && now <= set + 30 * min)) return 'golden'
  return now > rise && now < set ? 'day' : 'night'
}

export const ACTIVITY_COLORS = { ACTIVA: '#4ade80', MODERADA: '#facc15', LENTA: '#f87171' }

/** Nivel de actividad de los peces según tendencia, viento, temperatura y ventana. */
export function activityLevel(w, window) {
  const wind = Number(w.wind_kmh)
  const temp = Number(w.temp_c)
  if (w.trend === 'down_mild' || (window === 'golden' && wind >= 6 && wind <= 22)) return 'ACTIVA'
  if (w.trend === 'down_fast' || w.trend === 'up_fast' || wind > 28 || (temp < 14 && window === 'day')) return 'LENTA'
  return 'MODERADA'
}

/** Táctica sugerida (corta, para la carátula). En modo fijo no manda a cambiar de orilla. */
export function tacticHint(w, window, stayPut = false) {
  const wind = Number(w.wind_kmh)
  const temp = Number(w.temp_c)
  if (!stayPut && wind >= 10 && wind <= 25) return 'ORILLA VIENTO'
  if (temp < 18 || w.trend === 'up_fast' || w.trend === 'down_fast' || (window === 'day' && temp > 29)) return 'FONDO / LENTO'
  if (window === 'golden' && wind < 12 && temp >= 18) return 'SUPERFICIE / MEDIA'
  return 'MEDIA AGUA'
}

// ---- tablas solunares ---------------------------------------------------------------------
// Periodos mayores: la luna pasa por el meridiano (arriba o abajo del todo), ±1 h.
// Periodos menores: sale o se pone la luna, ±30 min. Posición de la luna con las fórmulas
// de baja precisión de SunCalc (error de pocos minutos: de sobra para esto).
const RAD = Math.PI / 180
const OBLIQ = RAD * 23.4397

function moonAt(ms, lat, lon) {
  const d = ms / DAY - 0.5 + 2440588 - 2451545
  const L = RAD * (218.316 + 13.176396 * d)
  const M = RAD * (134.963 + 13.064993 * d)
  const F = RAD * (93.272 + 13.22935 * d)
  const l = L + RAD * 6.289 * Math.sin(M)
  const b = RAD * 5.128 * Math.sin(F)
  const ra = Math.atan2(Math.sin(l) * Math.cos(OBLIQ) - Math.tan(b) * Math.sin(OBLIQ), Math.cos(l))
  const dec = Math.asin(Math.sin(b) * Math.cos(OBLIQ) + Math.cos(b) * Math.sin(OBLIQ) * Math.sin(l))
  const sidereal = RAD * (280.16 + 360.9856235 * d) + RAD * lon
  let H = (sidereal - ra) % (2 * Math.PI)
  if (H > Math.PI) H -= 2 * Math.PI
  if (H <= -Math.PI) H += 2 * Math.PI
  const phi = RAD * lat
  const alt = Math.asin(Math.sin(phi) * Math.sin(dec) + Math.cos(phi) * Math.cos(dec) * Math.cos(H))
  return { alt, H }
}

/** Instantes de la luna entre `from` y `to`: tránsito, tránsito inferior, salida y puesta. */
export function moonEvents(lat, lon, from, to) {
  const STEP = 10 * 60000
  const H0 = 0.133 * RAD // borde superior con refracción, aprox.
  const out = []
  // Malla alineada a 10 min: la misma muestra siempre cae en el mismo instante, así los
  // periodos no se mueven de un tick a otro (y la carátula no se vuelve a subir por nada).
  from = Math.floor(from / STEP) * STEP
  let prevT = from
  let prev = moonAt(from, lat, lon)
  for (let t = from + STEP; t <= to; t += STEP) {
    const cur = moonAt(t, lat, lon)
    const at = (a, b) => prevT + (STEP * a) / (a - b) // cruce por cero interpolado
    if (prev.alt - H0 < 0 && cur.alt - H0 >= 0) out.push({ kind: 'rise', t: at(prev.alt - H0, cur.alt - H0) })
    if (prev.alt - H0 >= 0 && cur.alt - H0 < 0) out.push({ kind: 'set', t: at(prev.alt - H0, cur.alt - H0) })
    if (prev.H < 0 && cur.H >= 0 && cur.H - prev.H < Math.PI) out.push({ kind: 'transit', t: at(prev.H, cur.H) })
    if (prev.H > 0 && cur.H < 0 && prev.H - cur.H > Math.PI) {
      // Cruza ±180°: el tránsito inferior.
      const a = prev.H - Math.PI
      const b = cur.H + Math.PI
      out.push({ kind: 'underfoot', t: at(a, b) })
    }
    prev = cur
    prevT = t
  }
  return out
}

/**
 * Periodos solunares alrededor de `now`: el actual (si lo hay), el siguiente y todos los de
 * hoy y mañana. Cada uno: { type: 'MAYOR'|'MENOR', start, end, center } en ms.
 */
export function solunar(lat, lon, now = Date.now()) {
  if (!Number.isFinite(lat) || !Number.isFinite(lon) || (lat === 0 && lon === 0)) return null
  // Hoy y mañana completos (más un margen), fijos durante el día.
  const d = new Date(now)
  const today = new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime()
  const periods = moonEvents(lat, lon, today - 2 * HOUR, today + 2 * DAY + 2 * HOUR).map((e) => {
    const major = e.kind === 'transit' || e.kind === 'underfoot'
    const half = major ? HOUR : HOUR / 2
    const min = (x) => Math.round(x / 60000) * 60000
    return { type: major ? 'MAYOR' : 'MENOR', start: min(e.t - half), end: min(e.t + half), center: min(e.t) }
  }).sort((a, b) => a.start - b.start)
  // Mayores primero cuando se solapan con un menor.
  const current = periods.filter((p) => p.start <= now && now < p.end).sort((a, b) => (a.type === 'MAYOR' ? -1 : 1) - (b.type === 'MAYOR' ? -1 : 1))[0] || null
  const next = periods.find((p) => p.start > now) || null
  return { current, next, periods: periods.filter((p) => p.end > today && p.start < today + 2 * DAY) }
}

/**
 * Lo solunar, simplificado para la muñeca: dentro de una ventana, "VENTANA MAYOR"/"MENOR";
 * si la próxima empieza en ≤ 90 min, "PRÓX. VENTANA 45m" (en pasos de 15 min, para no
 * volver a subir la carátula cada minuto); si no, la próxima con su hora: "MAYOR 14:20".
 * `offsetSec` es el desfase UTC del sitio (Open-Meteo); sin él usa la hora local del teléfono.
 */
export function solunarStatus(sol, now = Date.now(), offsetSec = null) {
  if (!sol) return null
  if (sol.current) {
    return { state: sol.current.type === 'MAYOR' ? 'major' : 'minor', label: `VENTANA ${sol.current.type}` }
  }
  if (sol.next) {
    const min = Math.max(15, Math.ceil((sol.next.start - now) / 60000 / 15) * 15)
    if (min <= 90) return { state: 'soon', label: `PRÓX. VENTANA ${min}m`, minutes: min }
    const at = clockAt(sol.next.start, offsetSec)
    return { state: 'later', label: `${sol.next.type} ${at}`, type: sol.next.type, at }
  }
  return { state: 'none', label: null }
}

/** "14:20": hora local de `ms`, con el desfase del sitio si se conoce. */
export function clockAt(ms, offsetSec = null) {
  const two = (n) => String(n).padStart(2, '0')
  if (Number.isFinite(offsetSec)) {
    const d = new Date(ms + offsetSec * 1000)
    return `${two(d.getUTCHours())}:${two(d.getUTCMinutes())}`
  }
  const d = new Date(ms)
  return `${two(d.getHours())}:${two(d.getMinutes())}`
}

/**
 * Para el registro de capturas: en qué ventana cayó (major, minor o none) y los minutos
 * respecto al centro de la ventana más cercana (negativo: antes del centro).
 */
export function catchSolunar(sol, now = Date.now()) {
  if (!sol || !sol.periods.length) return { solunar_window: null, solunar_offset_min: null }
  const nearest = sol.periods.reduce((a, b) => (Math.abs(b.center - now) < Math.abs(a.center - now) ? b : a))
  const inside = sol.current
  return {
    solunar_window: inside ? (inside.type === 'MAYOR' ? 'major' : 'minor') : 'none',
    solunar_offset_min: Math.round((now - (inside || nearest).center) / 60000),
  }
}

/** Todo lo táctico junto, calculado al dibujar (la ventana horaria cambia sin pedir clima). */
export function tactics(w, now = Date.now(), stayPut = false) {
  if (!w) return null
  const window = timeWindow(now, w.sunrise_ms, w.sunset_ms)
  const activity = activityLevel(w, window)
  return { window, activity, color: ACTIVITY_COLORS[activity], tactic: tacticHint(w, window, stayPut), trend_label: w.trend_label }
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
  const [coarse, arrow] = pressureTrend(delta)
  const [trend5, label] = pressureTrend5(delta)
  const [moonPct, moonName] = moonPhase(now)
  const daily = payload.daily || {}
  const offset = payload.utc_offset_seconds
  return {
    pressure_hpa: round1(pressure),
    pressure_trend: coarse,
    trend_arrow: arrow,
    delta_3h: round1(delta),
    trend: trend5,
    trend_label: label,
    sunrise_ms: localIsoToMs((daily.sunrise || [])[0], offset),
    sunset_ms: localIsoToMs((daily.sunset || [])[0], offset),
    // "07:05": hora local del sitio de pesca, tal como la da Open-Meteo (para la carátula).
    sunrise: hhmm((daily.sunrise || [])[0]),
    sunset: hhmm((daily.sunset || [])[0]),
    utc_offset_s: Number.isFinite(offset) ? offset : null,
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
    'daily=sunrise,sunset',
    'forecast_days=1',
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

// ---- señuelos de OpenFishing ------------------------------------------------------------
const OF_EVERY = 60 * 60000
const OF_RETRY = 10 * 60000

/** Montajes que se reconocen en las etiquetas de un señuelo ("free-rig", "FreeRig" y "Free Rig" valen igual). */
export const RIGS = ['Texas', 'Wacky', 'Free Rig', 'Dropshot', 'Jig Head', 'Carolina', 'Ned']
const rigKey = (t) => String(t).toLowerCase().replace(/[^a-z]/g, '').replace(/rig$/, '')

/** Los montajes de un señuelo según sus etiquetas, en el orden de RIGS. */
export function rigsOf(tags) {
  const have = new Set((Array.isArray(tags) ? tags : []).map(rigKey))
  return RIGS.filter((r) => have.has(rigKey(r)))
}

/** Lo que se ve en el reloj: el montaje primero, para que no lo corte un nombre largo. */
const label = (l) => (l.rig ? `${l.rig} · ${l.name}` : l.name)

/**
 * El inventario de OpenFishing como lista para el reloj: [{ id, name, rig? }], una entrada por
 * cada montaje etiquetado en el señuelo (sin etiquetas de montaje, el señuelo solo). Sin los perdidos ni los
 * accesorios (type "Accesorio": anzuelos, plomos…), por número de señuelo; con `onlyFavs`, solo
 * los favoritos si hay alguno. El color va en el nombre porque suele ser lo que los distingue.
 */
export function openFishingLures(rows, onlyFavs = true) {
  if (!Array.isArray(rows)) throw new Error('respuesta inesperada')
  const str = (v) => (v === null || v === undefined ? '' : String(v).replace(/\s+/g, ' ').trim())
  let use = rows.filter((l) => l && l.id && str(l.name) && !l.lost && !/^accesorio/i.test(str(l.type)))
  if (onlyFavs && use.some((l) => l.favourite)) use = use.filter((l) => l.favourite)
  const order = (l) => (Number.isFinite(l.lureNumber) ? l.lureNumber : Infinity)
  use.sort((a, b) => (order(a) === order(b) ? 0 : order(a) - order(b)))
  const out = use.map((l) => {
    const name = str(l.name)
    const color = str(l.color)
    const has = !color || name.toLowerCase().includes(color.toLowerCase())
    return { id: String(l.id), name: has ? name : `${name} ${color}`, l }
  })
  // Dos iguales: se distinguen por peso o tamaño, y si no, por su número.
  const count = {}
  out.forEach((x) => { count[x.name] = (count[x.name] || 0) + 1 })
  return out.flatMap(({ id, name, l }) => {
    const extra = l.weight ? `${l.weight}g` : l.size ? `${l.size}cm` : `#${l.lureNumber}`
    const base = { id, name: count[name] < 2 ? name : `${extra} ${name}` }
    const rigs = rigsOf(l.tags)
    return rigs.length ? rigs.map((rig) => ({ ...base, rig })) : [base]
  })
}

// ---- estado de la app -------------------------------------------------------------------
let lures = []
let ofLures = null // [{ id, name, rig? }] de OpenFishing en uso, o null si manda la lista del teléfono
let ofNext = 0 // cuándo volver a pedirlos
let syncNext = 0 // tras un fallo al subir, cuándo reintentar
let idx = 0
let weather = null
let lastFetch = 0

let autoPlace = null // [lat, lon] del teléfono, si hay
let warnedNoFix = false

const num = (v) => (Number.isFinite(Number(v)) ? Number(v) : 0)
const useAuto = (watch) => watch.settings.autoLocation !== false && typeof watch.location === 'function'
const manualPlace = (watch) => [num(watch.settings.lat), num(watch.settings.lon)]
const place = (watch) => {
  const m = manualPlace(watch)
  if (useAuto(watch) && autoPlace) return autoPlace
  return m
}
const hasPlace = (watch) => place(watch).some((x) => x !== 0)

const currentSolunar = (watch, now = Date.now()) => (hasPlace(watch) ? solunar(place(watch)[0], place(watch)[1], now) : null)

/** Pide la ubicación al teléfono; si no hay, se queda con la última conocida o la manual. */
async function locate(watch) {
  if (!useAuto(watch)) return
  try {
    const p = await watch.location({ maxAgeMin: 30 })
    if (p && Number.isFinite(p.lat) && Number.isFinite(p.lon)) {
      // 3 decimales (~100 m): de sobra para el clima y no guarda la posición exacta.
      autoPlace = [Math.round(p.lat * 1000) / 1000, Math.round(p.lon * 1000) / 1000]
      watch.storage.set('autoPlace', autoPlace)
    } else if (!autoPlace && !warnedNoFix) {
      warnedNoFix = true
      watch.log('ubicación: el teléfono no dio posición; uso la de los ajustes')
    }
  } catch (e) {
    watch.log(`ubicación: ${e.message}`)
  }
}
const catches = (watch) => watch.storage.get('catches', [])

const ofConfig = (watch) => {
  let url = String(watch.settings.ofUrl || '').trim().replace(/\/+$/, '')
  if (url && !/^[a-z]+:\/\//i.test(url)) url = `https://${url}` // "openfishing.ejemplo.net" también vale
  const token = String(watch.settings.ofToken || '').trim()
  // El token viaja en la petición: solo por HTTPS.
  return /^https:\/\//i.test(url) && token ? { url, token } : null
}

/** Pone en uso la lista de OpenFishing (si hay) o la del teléfono, sin perder el señuelo actual. */
function useLures(watch, fromOf) {
  ofLures = fromOf && fromOf.length ? fromOf : null
  if (ofLures) {
    lures = ofLures.map(label)
    // El mismo señuelo y montaje; si ese montaje ya no está, al menos el mismo señuelo.
    const cur = watch.storage.get('ofLure', null) || {}
    const same = ofLures.findIndex((l) => l.id === cur.id && (l.rig || null) === (cur.rig || null))
    idx = Math.max(0, same >= 0 ? same : ofLures.findIndex((l) => l.id === cur.id))
    return
  }
  lures = String(watch.settings.lures || '')
    .split('\n')
    .map((s) => s.trim())
    .filter(Boolean)
  if (!lures.length) lures = ['Señuelo']
  // El señuelo actual: se cambia con anterior/siguiente en el reloj o se marca en el teléfono.
  // Vive en watch.storage.lure (el teléfono lo escribe ahí al marcarlo); el ajuste es el inicial.
  idx = Math.min(Math.max(0, Math.trunc(num(watch.storage.get('lure', watch.settings.lure)))), lures.length - 1)
}

/** Baja los señuelos cada hora; sin red se queda con la copia y reintenta a los 10 min. */
async function refreshLures(watch) {
  const cfg = ofConfig(watch)
  if (!cfg || Date.now() < ofNext) return
  ofNext = Date.now() + OF_RETRY
  try {
    const r = await fetch(`${cfg.url}/api/v1/lures`, { headers: { Authorization: `Bearer ${cfg.token}`, Accept: 'application/json' } })
    if (r.status === 401) throw new Error('el token no es válido')
    if (!r.ok) throw new Error(`HTTP ${r.status}`)
    const list = openFishingLures(await r.json(), watch.settings.ofFavs !== false)
    ofNext = Date.now() + OF_EVERY
    const before = JSON.stringify(ofLures)
    watch.storage.set('ofLures', list)
    useLures(watch, list)
    if (JSON.stringify(ofLures) !== before) {
      watch.log(list.length ? `OpenFishing: ${list.length} señuelos` : 'OpenFishing: sin señuelos; uso la lista del teléfono')
      await render(watch)
    }
  } catch (e) {
    watch.log(`OpenFishing: ${e.message}; uso ${ofLures ? 'la última copia' : 'la lista del teléfono'}`)
  }
}

export function lines(lure, today, w, placeSet = true, sol = null, tac = null) {
  const suffix = ` | ${today}`
  const l1 = fit(`${fit(lure, MUSIC_MAX - enc.encode(suffix).length)}${suffix}`, MUSIC_MAX)
  let l2
  if (w) l2 = `${Math.round(w.pressure_hpa)} hPa${w.trend_arrow || '→'} | ${Math.round(w.wind_kmh)} km/h`
  else l2 = placeSet ? 'Clima sin datos' : 'Configura lat/lon'
  // Ventana solunar: dentro, el aviso y la táctica del momento; cerca, la cuenta corta.
  if (sol && (sol.state === 'major' || sol.state === 'minor')) l2 = tac ? `${sol.label} · ${tac.tactic}` : sol.label
  else if (sol && sol.state === 'soon') l2 = `${l2} | PRÓX ${sol.minutes}m`
  return [l1, fit(l2, MUSIC_MAX)]
}

async function render(watch) {
  const today = countToday(catches(watch))
  const sol = solunarStatus(currentSolunar(watch), Date.now(), weather ? weather.utc_offset_s : null)
  const tac = tactics(weather, Date.now(), watch.settings.stayPut === true)
  const [l1, l2] = lines(lures[idx], today, weather, hasPlace(watch), sol, tac)
  // Datos para la carátula de pesca (companion/faces/js/fishing.js). Solo existe en CMF Companion.
  if (typeof watch.publish === 'function') {
    watch.publish('state', {
      lure: lures[idx],
      today,
      weather,
      placeSet: hasPlace(watch),
      auto: useAuto(watch) && !!autoPlace,
      tactics: tac,
      solunar: sol,
    })
  }
  await watch.status(l1, l2)
  if (weather) {
    await watch.ticker(`${Math.round(weather.pressure_hpa)} hPa${weather.trend_arrow} ${weather.wind_cardinal}`, weather.temp_c)
  }
}

async function refreshWeather(watch) {
  lastFetch = Date.now()
  await locate(watch)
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

/** Marca como subidas las capturas `ids` y recorta las viejas ya subidas. */
function markSynced(watch, ids) {
  // Releer: pudo entrar otra captura mientras esperábamos la red.
  const now = catches(watch).map((c) => (ids.has(c.id) ? { ...c, synced: true } : c))
  const synced = now.filter((c) => c.synced)
  const keep = new Set(synced.slice(Math.max(0, synced.length - KEEP_SYNCED)).map((c) => c.id))
  watch.storage.set('catches', now.filter((c) => !c.synced || keep.has(c.id)))
}

/** Sube las pendientes: a OpenFishing si está configurado; si no, a Supabase. `now`: sin esperar. */
async function sync(watch, now = false) {
  const cfg = ofConfig(watch)
  if (!cfg) return syncSupabase(watch)
  if (!now && Date.now() < syncNext) return
  const todo = catches(watch).filter((c) => !c.synced).slice(0, 200)
  if (!todo.length) return
  syncNext = Date.now() + OF_RETRY
  try {
    const r = await fetch(`${cfg.url}/reloj/catches`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${cfg.token}`, 'Content-Type': 'application/json' },
      body: JSON.stringify(todo.map(({ synced, ...rest }) => rest)),
    })
    if (r.status === 401) throw new Error('el token no es válido')
    if (!r.ok) throw new Error(`HTTP ${r.status}`)
    const res = await r.json()
    const sent = new Set(todo.map((c) => c.id))
    const saved = new Set((res.saved || []).filter((id) => sent.has(id)))
    markSynced(watch, saved)
    const bad = Object.values(res.rejected || {})
    if (!bad.length) syncNext = 0
    watch.log(`OpenFishing: ${saved.size} capturas subidas${bad.length ? `, ${bad.length} rechazadas (${bad[0]})` : ''}`)
  } catch (e) {
    watch.log(`OpenFishing: capturas pendientes, reintento luego (${e.message})`)
  }
}

async function syncSupabase(watch) {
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
      body: JSON.stringify(todo.map(({ synced, lure_id, rig, ...rest }) => rest)),
    })
    if (!r.ok) throw new Error(`HTTP ${r.status}`)
    markSynced(watch, new Set(todo.map((c) => c.id)))
    watch.log(`Supabase: ${todo.length} capturas subidas`)
  } catch (e) {
    watch.log(`Supabase: sincronización diferida (${e.message})`)
  }
}

export default {
  async start(watch) {
    ofNext = 0
    syncNext = 0
    // A medio configurar no se conecta: que al menos quede dicho en el registro.
    if (!ofConfig(watch) && (watch.settings.ofUrl || watch.settings.ofToken)) {
      watch.log(`OpenFishing sin conectar: ${!watch.settings.ofToken ? 'falta el token' : !watch.settings.ofUrl ? 'falta la dirección' : 'la dirección debe ser https://'}`)
    }
    useLures(watch, ofConfig(watch) ? watch.storage.get('ofLures', null) : null)
    autoPlace = watch.storage.get('autoPlace', null)
    const cached = watch.storage.get('weather', null)
    weather = cached ? { ...cached, stale: true } : null
    await render(watch)
    await refreshWeather(watch)
    await refreshLures(watch)
    await sync(watch)
  },

  async onButton(watch, button) {
    if (button === 'next' || button === 'prev') {
      idx = (idx + (button === 'next' ? 1 : lures.length - 1)) % lures.length
      if (ofLures) watch.storage.set('ofLure', { id: ofLures[idx].id, rig: ofLures[idx].rig || null })
      else watch.storage.set('lure', idx)
      await render(watch)
    } else if (button === 'play' || button === 'pause') {
      const [lat, lon] = place(watch)
      const c = { ...makeCatch(lures[idx], lat, lon, weather), ...catchSolunar(currentSolunar(watch)) }
      if (ofLures) {
        // Para OpenFishing: el señuelo por id y el montaje aparte (allá es `presentation`).
        const l = ofLures[idx]
        c.lure = l.name
        c.lure_id = l.id
        if (l.rig) c.rig = l.rig
      }
      const all = catches(watch)
      all.push(c)
      watch.storage.set('catches', all)
      const n = countToday(all)
      await watch.card(fit(`Captura #${n}`, TITLE_MAX), fit(`Captura #${n} guardada (${lures[idx]})`, BODY_MAX))
      await render(watch)
      await sync(watch, true)
    }
  },

  async tick(watch) {
    const every = Math.max(1, num(watch.settings.refreshMin) || 15) * 60000
    // Sin posición automática todavía (p. ej. el permiso se dio después de arrancar):
    // se reintenta cada tick en vez de esperar a la siguiente vuelta del clima.
    if (Date.now() - lastFetch >= every) await refreshWeather(watch)
    else if (useAuto(watch) && !autoPlace) {
      await locate(watch)
      if (autoPlace) await refreshWeather(watch)
    }
    await refreshLures(watch)
    // El día cambia a medianoche: el contador de hoy se recalcula al dibujar.
    await render(watch)
    await sync(watch)
  },
}
