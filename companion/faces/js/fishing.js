// Carátula de pesca para CMF Companion. Dibuja lo que publica la app de pesca
// (companion/apps/fishing.js) con watch.publish('state', …): clima, lectura táctica, ventana
// solunar, capturas de hoy y señuelo. El teléfono la vuelve a dibujar y a subir cuando cambian.
// Layout (466×466, textos dentro de un radio de 200 px desde el centro):
//   y 35–165  libre para la hora del reloj (estilo 2 en x 80, y 40: los estilos 0, 1 y 4 son
//             verticales en el Watch 3 Pro y tapan los datos)
//   y 175–285 presión (valor, flecha, tendencia en palabras) | viento y temperatura
//   y 287     etiqueta de la ventana solunar (VENTANA MAYOR/MENOR, VENTANA 45m o MAYOR 14:20)
//   y 318     barra táctica, siempre: ● ACTIVIDAD · TÁCTICA
//   y 354     luna y capturas de hoy · y 390 señuelo (22→14 px y "…" si no cabe)
//   y 418     ↑ amanecer ↓ atardecer (o SIN RED)

export const face = {
  id: 'fishing',
  name: 'Pesca',
  version: '2.4.1',
  author: 'CMF Companion',
  description: 'Presión y su tendencia, viento, temperatura, actividad y táctica sugerida, ventana solunar, luna, capturas de hoy y señuelo.',
  tags: ['live', 'fishing', 'weather'],
  live: 'Clima, táctica y capturas de la app de pesca',
  clock: { style: 2, x: 80, y: 40, color: '#ffffff' },
  settings: [
    { key: 'accent', label: 'Color de etiquetas', type: 'color', default: '#22d3ee' },
    { key: 'warm', label: 'Color del viento', type: 'color', default: '#facc15' },
    { key: 'lureColor', label: 'Color del señuelo', type: 'color', default: '#fef08a' },
    { key: 'waves', label: 'Olas al fondo', type: 'boolean', default: true },
  ],
}

const SYNODIC = 29.530588853
const REF_NEW_MOON = Date.UTC(2000, 0, 6, 18, 14)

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

const C = 233
const SAFE_R = 200

/** Ancho disponible a la altura y dentro del círculo seguro. */
const safeWidth = (y) => 2 * Math.sqrt(Math.max(0, SAFE_R * SAFE_R - (y - C) * (y - C)))

/** Texto que cabe en maxWidth: baja la fuente de `from` a `to` px y, si aún no cabe, corta con "…". */
function fitFont(ctx, text, maxWidth, from, to, weight = 'bold') {
  for (let px = from; px >= to; px--) {
    ctx.font = `${weight} ${px}px sans-serif`
    if (ctx.measureText(text).width <= maxWidth) return text
  }
  return fitText(ctx, text, maxWidth)
}

/** Varios trozos de texto en una línea, centrados en cx: [{ text, font, color, gap }]. */
function row(ctx, cx, y, parts) {
  const widths = parts.map((p) => {
    ctx.font = p.font
    return ctx.measureText(p.text).width
  })
  const total = widths.reduce((a, w, i) => a + w + (i ? parts[i].gap ?? 6 : 0), 0)
  let x = cx - total / 2
  ctx.textAlign = 'left'
  parts.forEach((p, i) => {
    if (i) x += p.gap ?? 6
    ctx.font = p.font
    ctx.fillStyle = p.color
    if (p.draw) p.draw(x, widths[i])
    else ctx.fillText(p.text, x, y)
    x += widths[i]
  })
  ctx.textAlign = 'center'
}

function pill(ctx, cx, y, text, bg, fg, px = 20, h = 32) {
  text = fitFont(ctx, text, safeWidth(y) - 56, px, Math.min(px, 13))
  const w = ctx.measureText(text).width + 24
  ctx.beginPath()
  if (ctx.roundRect) ctx.roundRect(cx - w / 2, y - h / 2, w, h, h / 2)
  else ctx.rect(cx - w / 2, y - h / 2, w, h)
  ctx.fillStyle = bg
  ctx.fill()
  ctx.fillStyle = fg
  ctx.fillText(text, cx, y + 1)
}

export default function draw(ctx, env) {
  const { size, settings, now } = env
  const accent = settings.accent || '#22d3ee'
  const warm = settings.warm || '#facc15'
  const lureColor = settings.lureColor || '#fef08a'
  const state = env.data && env.data.fishing && env.data.fishing.state
  const w = state && state.weather
  const t = state && state.tactics
  const sol = state && state.solunar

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
      ctx.strokeStyle = `rgba(34, 211, 238, ${0.08 + i * 0.03})`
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

  // Separadores del bloque central (y 175–285).
  ctx.strokeStyle = 'rgba(148, 163, 184, 0.35)'
  ctx.lineWidth = 2
  ctx.beginPath()
  ctx.moveTo(82, 175)
  ctx.lineTo(size - 82, 175)
  ctx.moveTo(C, 186)
  ctx.lineTo(C, 276)
  ctx.moveTo(96, 287)
  ctx.lineTo(size - 96, 287)
  ctx.stroke()

  const left = C - 76
  const right = C + 76
  const colW = 140
  ctx.font = 'bold 15px sans-serif'
  ctx.fillStyle = accent
  ctx.fillText('PRESIÓN', left, 192)
  ctx.fillText('VIENTO', right, 192)

  if (w) {
    // Presión: "1020 hPa ↓" y la tendencia en palabras.
    row(ctx, left, 228, [
      { text: String(Math.round(w.pressure_hpa)), font: 'bold 36px sans-serif', color: '#ffffff' },
      { text: 'hPa', font: 'bold 16px sans-serif', color: '#cbd5e1', gap: 4 },
      {
        text: 'MM', font: 'bold 16px sans-serif', color: '#ffffff', gap: 4,
        draw: (x, wd) => arrow(ctx, x + wd / 2, 229, w.pressure_trend, 10, { up: '#4ade80', down: '#fb923c', steady: accent }),
      },
    ])
    ctx.fillStyle = '#cbd5e1'
    ctx.fillText(fitFont(ctx, w.trend_label || '', colW, 18, 14), left, 264)

    // Viento: "8 km/h NE" y la temperatura.
    const windText = `${Math.round(w.wind_kmh)} km/h`
    ctx.font = 'bold 30px sans-serif'
    const big = ctx.measureText(windText).width > colW - 40 ? 'bold 24px sans-serif' : 'bold 30px sans-serif'
    row(ctx, right, 228, [
      { text: windText, font: big, color: warm },
      { text: w.wind_cardinal || '', font: 'bold 18px sans-serif', color: accent },
    ])
    ctx.fillStyle = '#ffffff'
    ctx.font = 'bold 26px sans-serif'
    ctx.fillText(`${Math.round(w.temp_c)}°C`, right, 264)
  } else {
    ctx.fillStyle = '#64748b'
    ctx.font = 'bold 22px sans-serif'
    ctx.fillText('—', left, 232)
    ctx.fillText('—', right, 232)
  }

  // Ventana solunar: etiqueta compacta sobre la línea de abajo del bloque central (y 287).
  if (sol && sol.state !== 'none' && sol.label) {
    const inside = sol.state === 'major' || sol.state === 'minor'
    const label = inside ? sol.label : sol.label.replace('PRÓX. ', '')
    const bgc = sol.state === 'major' ? '#4ade80' : sol.state === 'minor' ? '#a3e635' : '#1e293b'
    // Dentro: verde; a ≤ 90 min: amarillo; más lejos: la próxima con su hora, en gris claro.
    const fg = inside ? '#052e16' : sol.state === 'soon' ? '#facc15' : '#cbd5e1'
    pill(ctx, C, 287, label, bgc, fg, 14, 22)
  }

  // Barra táctica (y 318): siempre la actividad y la táctica (ritmo y profundidad).
  const barY = 318
  if (t) {
    ctx.fillStyle = t.color || '#facc15'
    ctx.fillText(fitFont(ctx, `● ${t.activity} · ${t.tactic}`, safeWidth(barY) - 40, 20, 15), C, barY)
  } else {
    ctx.fillStyle = '#94a3b8'
    const why = !state ? 'Abre la app de pesca' : state.placeSet === false ? 'Sin ubicación: revisa la app' : 'Sin datos del clima'
    ctx.fillText(fitFont(ctx, why, safeWidth(barY) - 40, 17, 14, '600'), C, barY)
  }

  // Luna y capturas (y 354), en blanco para leerse al sol.
  const moon = moonOf(now.getTime())
  const today = state ? Number(state.today) || 0 : 0
  row(ctx, C, 354, [
    { text: 'MM', font: 'bold 20px sans-serif', color: warm, draw: (x, wd) => drawMoon(ctx, x + wd / 2, 354, 12, moon.phase, '#facc15') },
    { text: `${moon.pct}%`, font: 'bold 20px sans-serif', color: '#ffffff', gap: 8 },
    { text: '·', font: 'bold 20px sans-serif', color: '#64748b', gap: 14 },
    { text: `${today} cap.`, font: 'bold 20px sans-serif', color: '#ffffff', gap: 14 },
  ])

  // Señuelo (y 390): de 22 a 14 px y "…" solo si aun así no cabe; "--" sin datos.
  ctx.fillStyle = state && state.lure ? lureColor : '#64748b'
  ctx.fillText(fitFont(ctx, state && state.lure ? String(state.lure) : '--', safeWidth(390) - 8, 22, 14), C, 390)
  // Amanecer y atardecer (y 418), hora local del sitio; sin conexión manda el aviso.
  if (w && w.stale) {
    ctx.fillStyle = '#fb923c'
    ctx.font = 'bold 14px sans-serif'
    ctx.fillText('SIN RED', C, 418)
  } else if (w && w.sunrise && w.sunset) {
    const f = 'bold 16px sans-serif'
    row(ctx, C, 418, [
      { text: '↑', font: f, color: '#fbbf24' },
      { text: w.sunrise, font: f, color: '#e2e8f0', gap: 3 },
      { text: '↓', font: f, color: '#fb923c', gap: 14 },
      { text: w.sunset, font: f, color: '#e2e8f0', gap: 3 },
    ])
  }
}
