// Carátula de pesca para CMF Companion. Dibuja lo que publica la app de pesca
// (companion/apps/fishing.js) con watch.publish('state', …): clima, capturas de hoy y señuelo.
// El teléfono la vuelve a dibujar y a subir cuando esos datos cambian.
// La franja de arriba (y≈60–170) queda libre: ahí pinta el reloj su propia hora.

export const face = {
  id: 'fishing',
  name: 'Pesca',
  version: '1.0.0',
  author: 'CMF Companion',
  description: 'Presión y su tendencia, viento, temperatura, luna, capturas de hoy y el señuelo actual.',
  tags: ['live', 'fishing', 'weather'],
  live: 'Clima y capturas de la app de pesca',
  clock: { style: 0, x: 113, y: 66, color: '#ffffff' },
  settings: [
    { key: 'accent', label: 'Color de etiquetas', type: 'color', default: '#22d3ee' },
    { key: 'warm', label: 'Color de valores', type: 'color', default: '#facc15' },
    { key: 'waves', label: 'Olas al fondo', type: 'boolean', default: true },
  ],
}

const SYNODIC = 29.530588853
const REF_NEW_MOON = Date.UTC(2000, 0, 6, 18, 14)
const DAYS = ['DOM', 'LUN', 'MAR', 'MIÉ', 'JUE', 'VIE', 'SÁB']
const MONTHS = ['ENE', 'FEB', 'MAR', 'ABR', 'MAY', 'JUN', 'JUL', 'AGO', 'SEP', 'OCT', 'NOV', 'DIC']

function moonOf(ms) {
  const days = (ms - REF_NEW_MOON) / 86400000
  const phase = (((days % SYNODIC) + SYNODIC) % SYNODIC) / SYNODIC
  const pct = Math.round(((1 - Math.cos(2 * Math.PI * phase)) / 2) * 100)
  let name
  if (phase < 0.0625 || phase >= 0.9375) name = 'Nueva'
  else if (phase < 0.4375) name = 'Creciente'
  else if (phase < 0.5625) name = 'Llena'
  else name = 'Menguante'
  return { phase, pct, name }
}

/** Luna iluminada según la fase (0 nueva, 0.5 llena; creciente ilumina la derecha). */
function drawMoon(ctx, cx, cy, r, phase, color) {
  ctx.save()
  ctx.beginPath()
  ctx.arc(cx, cy, r, 0, Math.PI * 2)
  ctx.fillStyle = '#1f2937'
  ctx.fill()
  const waxing = phase < 0.5
  const k = Math.cos(phase * 2 * Math.PI) // 1 nueva, -1 llena
  ctx.beginPath()
  // Borde iluminado: media circunferencia del lado de la luz…
  ctx.arc(cx, cy, r, -Math.PI / 2, Math.PI / 2, !waxing)
  // …y el terminador, una semielipse de ancho r·|k|.
  const rx = Math.abs(k) * r
  const steps = 24
  for (let i = 0; i <= steps; i++) {
    const t = Math.PI / 2 - (i / steps) * Math.PI
    const side = (waxing ? 1 : -1) * (k > 0 ? 1 : -1)
    ctx.lineTo(cx + side * rx * Math.cos(t), cy + r * Math.sin(t))
  }
  ctx.closePath()
  ctx.fillStyle = color
  ctx.fill()
  ctx.lineWidth = 2
  ctx.strokeStyle = color
  ctx.beginPath()
  ctx.arc(cx, cy, r, 0, Math.PI * 2)
  ctx.stroke()
  ctx.restore()
}

function arrow(ctx, cx, cy, trend, size, colors) {
  ctx.save()
  ctx.translate(cx, cy)
  if (trend === 'down') ctx.rotate(Math.PI)
  else if (trend !== 'up') ctx.rotate(Math.PI / 2)
  ctx.beginPath()
  ctx.moveTo(0, -size)
  ctx.lineTo(size * 0.8, 0)
  ctx.lineTo(size * 0.32, 0)
  ctx.lineTo(size * 0.32, size)
  ctx.lineTo(-size * 0.32, size)
  ctx.lineTo(-size * 0.32, 0)
  ctx.lineTo(-size * 0.8, 0)
  ctx.closePath()
  ctx.fillStyle = trend === 'up' ? colors.up : trend === 'down' ? colors.down : colors.steady
  ctx.fill()
  ctx.restore()
}

function fitText(ctx, text, maxWidth) {
  if (ctx.measureText(text).width <= maxWidth) return text
  let t = text
  while (t.length > 1 && ctx.measureText(t + '…').width > maxWidth) t = t.slice(0, -1)
  return t + '…'
}

export default function draw(ctx, env) {
  const { size, settings, now } = env
  const accent = settings.accent || '#22d3ee'
  const warm = settings.warm || '#facc15'
  const c = size / 2
  const state = env.data && env.data.fishing && env.data.fishing.state
  const w = state && state.weather

  // Fondo: noche sobre el agua.
  const bg = ctx.createLinearGradient(0, 0, 0, size)
  bg.addColorStop(0, '#020617')
  bg.addColorStop(0.62, '#04121f')
  bg.addColorStop(1, '#062a3a')
  ctx.fillStyle = bg
  ctx.fillRect(0, 0, size, size)
  if (settings.waves !== false) {
    ctx.lineWidth = 2
    for (let i = 0; i < 4; i++) {
      const y = 372 + i * 22
      ctx.strokeStyle = `rgba(34, 211, 238, ${0.10 + i * 0.04})`
      ctx.beginPath()
      for (let x = 0; x <= size; x += 6) {
        const yy = y + Math.sin(x / 34 + i * 1.7) * 5
        if (x === 0) ctx.moveTo(x, yy)
        else ctx.lineTo(x, yy)
      }
      ctx.stroke()
    }
  }

  ctx.textAlign = 'center'
  ctx.textBaseline = 'middle'

  // Fecha bajo la hora del reloj.
  ctx.fillStyle = '#94a3b8'
  ctx.font = 'bold 18px sans-serif'
  ctx.fillText(`${DAYS[now.getDay()]} ${now.getDate()} ${MONTHS[now.getMonth()]}`, c, 186)

  ctx.strokeStyle = 'rgba(148, 163, 184, 0.35)'
  ctx.lineWidth = 2
  ctx.beginPath()
  ctx.moveTo(78, 206)
  ctx.lineTo(size - 78, 206)
  ctx.moveTo(c, 218)
  ctx.lineTo(c, w ? 316 : 284)
  ctx.moveTo(92, 328)
  ctx.lineTo(size - 92, 328)
  ctx.stroke()

  const left = c - 76
  const right = c + 76
  ctx.font = 'bold 15px sans-serif'
  ctx.fillStyle = accent
  ctx.fillText('PRESIÓN', left, 228)
  ctx.fillText('VIENTO', right, 228)

  if (w) {
    ctx.fillStyle = '#ffffff'
    ctx.font = 'bold 46px sans-serif'
    ctx.fillText(String(Math.round(w.pressure_hpa)), left, 266)
    ctx.font = 'bold 20px sans-serif'
    ctx.fillStyle = warm
    ctx.fillText('hPa', left - 14, 302)
    arrow(ctx, left + 26, 301, w.pressure_trend, 11, { up: '#4ade80', down: '#fb923c', steady: accent })

    ctx.fillStyle = warm
    ctx.font = 'bold 30px sans-serif'
    ctx.fillText(`${Math.round(w.wind_kmh)} km/h`, right, 260)
    ctx.font = 'bold 20px sans-serif'
    ctx.fillStyle = accent
    ctx.fillText(w.wind_cardinal || '', right - 34, 298)
    ctx.fillStyle = '#ffffff'
    ctx.font = 'bold 26px sans-serif'
    ctx.fillText(`${Math.round(w.temp_c)}°C`, right + 22, 298)
  } else {
    ctx.fillStyle = '#64748b'
    ctx.font = 'bold 22px sans-serif'
    ctx.fillText('—', left, 270)
    ctx.fillText('—', right, 270)
    ctx.font = '600 14px sans-serif'
    const why = !state ? 'Abre la app de pesca' : state.placeSet === false ? 'Configura lat/lon' : 'Sin datos del clima'
    ctx.fillText(why, c, 306)
  }

  // Luna y capturas.
  const moon = moonOf(now.getTime())
  drawMoon(ctx, c - 92, 356, 13, moon.phase, warm)
  ctx.textAlign = 'left'
  ctx.fillStyle = warm
  ctx.font = 'bold 19px sans-serif'
  ctx.fillText(`${moon.pct}%`, c - 72, 357)
  ctx.textAlign = 'right'
  ctx.fillStyle = '#ffffff'
  ctx.font = 'bold 19px sans-serif'
  const today = state ? Number(state.today) || 0 : 0
  ctx.fillText(`${today} ${today === 1 ? 'captura' : 'capturas'}`, c + 104, 357)

  ctx.textAlign = 'center'
  if (state && state.lure) {
    ctx.fillStyle = accent
    ctx.font = 'bold 18px sans-serif'
    ctx.fillText(fitText(ctx, String(state.lure), 250), c, 390)
  }
  if (w && w.stale) {
    ctx.fillStyle = '#fb923c'
    ctx.font = 'bold 13px sans-serif'
    ctx.fillText('SIN RED', c, 414)
  }
}
