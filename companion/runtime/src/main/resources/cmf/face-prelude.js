// Canvas 2D shim for cmfkit watch faces in QuickJS (see web/src/lib/faces/render.worker.ts).
// The context records drawing commands; Kotlin (face/Canvas2D.kt) replays them on a raster.
// Commands are flushed in batches: before pixel reads/writes, self-copies and at the end.
// `__k` is bound from Kotlin (FaceHost.kt): run(json), measure(font, text), read(x, y, w, h),
// write(bytes, x, y, w, h, dx, dy, dw, dh).
;(() => {
  const k = globalThis.__k
  let ops = []
  const flush = () => {
    if (ops.length) {
      k.run(JSON.stringify(ops))
      ops = []
    }
  }
  const num = (v) => {
    const n = Number(v)
    return Number.isFinite(n) ? n : NaN
  }
  const finite = (...xs) => xs.every((x) => Number.isFinite(x))

  let nextGradient = 1
  class CanvasGradient {
    constructor(id) { this._id = id }
    addColorStop(offset, color) {
      const o = num(offset)
      if (!(o >= 0 && o <= 1)) throw new RangeError('addColorStop offset must be within 0..1')
      ops.push(['gs', this._id, o, String(color)])
    }
  }

  class ImageData {
    constructor(a, b, c) {
      if (a instanceof Uint8ClampedArray) {
        this.data = a
        this.width = b
        this.height = c ?? a.length / 4 / b
      } else {
        this.width = a
        this.height = b
        this.data = new Uint8ClampedArray(a * b * 4)
      }
    }
  }
  globalThis.ImageData = ImageData

  const defaults = {
    fillStyle: '#000000', strokeStyle: '#000000', lineWidth: 1, lineCap: 'butt', lineJoin: 'miter',
    miterLimit: 10, font: '10px sans-serif', textAlign: 'start', textBaseline: 'alphabetic',
    globalAlpha: 1, globalCompositeOperation: 'source-over', shadowBlur: 0, shadowColor: 'rgba(0, 0, 0, 0)',
    shadowOffsetX: 0, shadowOffsetY: 0, lineDashOffset: 0, imageSmoothingEnabled: true,
    imageSmoothingQuality: 'low', filter: 'none', direction: 'ltr', letterSpacing: '0px',
  }

  function makeContext(size) {
    let state = Object.assign({}, defaults, { dash: [] })
    const stack = []
    const canvas = { width: size, height: size }
    const ctx = { canvas }
    canvas.getContext = () => ctx

    for (const key of Object.keys(defaults)) {
      Object.defineProperty(ctx, key, {
        enumerable: true,
        get: () => state[key],
        set: (v) => {
          if (key === 'fillStyle' || key === 'strokeStyle') {
            if (v instanceof CanvasGradient) {
              state[key] = v
              ops.push(['p', key, { g: v._id }])
              return
            }
            if (typeof v !== 'string') return
          } else if (typeof defaults[key] === 'number') {
            v = num(v)
            if (!Number.isFinite(v)) return
            if (key === 'lineWidth' && v <= 0) return
            if (key === 'globalAlpha' && (v < 0 || v > 1)) return
          } else {
            v = String(v)
          }
          state[key] = v
          ops.push(['p', key, v])
        },
      })
    }

    const tf = (a, b, c, d, e, f) => ops.push(['tf', a, b, c, d, e, f])
    Object.assign(ctx, {
      save() { stack.push(Object.assign({}, state, { dash: state.dash.slice() })); ops.push(['sv']) },
      restore() { if (stack.length) { state = stack.pop(); ops.push(['rs']) } },
      translate(x, y) { x = num(x); y = num(y); if (finite(x, y)) tf(1, 0, 0, 1, x, y) },
      rotate(a) { a = num(a); if (finite(a)) tf(Math.cos(a), Math.sin(a), -Math.sin(a), Math.cos(a), 0, 0) },
      scale(x, y) { x = num(x); y = num(y); if (finite(x, y)) tf(x, 0, 0, y, 0, 0) },
      transform(a, b, c, d, e, f) { const v = [a, b, c, d, e, f].map(num); if (finite(...v)) tf(...v) },
      setTransform(a, b, c, d, e, f) {
        if (a !== undefined && typeof a === 'object') ({ a, b, c, d, e, f } = a)
        const v = a === undefined ? [1, 0, 0, 1, 0, 0] : [a, b, c, d, e, f].map(num)
        if (finite(...v)) ops.push(['st', ...v])
      },
      resetTransform() { ops.push(['st', 1, 0, 0, 1, 0, 0]) },
      getTransform() { return k.transform ? k.transform() : { a: 1, b: 0, c: 0, d: 1, e: 0, f: 0 } },

      beginPath() { ops.push(['bp']) },
      closePath() { ops.push(['z']) },
      moveTo(x, y) { x = num(x); y = num(y); if (finite(x, y)) ops.push(['m', x, y]) },
      lineTo(x, y) { x = num(x); y = num(y); if (finite(x, y)) ops.push(['l', x, y]) },
      bezierCurveTo(a, b, c, d, e, f) { const v = [a, b, c, d, e, f].map(num); if (finite(...v)) ops.push(['c', ...v]) },
      quadraticCurveTo(a, b, c, d) { const v = [a, b, c, d].map(num); if (finite(...v)) ops.push(['q', ...v]) },
      arc(x, y, r, s, e, ccw = false) {
        const v = [x, y, r, s, e].map(num)
        if (!finite(...v)) return
        if (v[2] < 0) throw new RangeError('The radius provided is negative.')
        ops.push(['a', ...v, !!ccw])
      },
      ellipse(x, y, rx, ry, rot, s, e, ccw = false) {
        const v = [x, y, rx, ry, rot, s, e].map(num)
        if (!finite(...v)) return
        if (v[2] < 0 || v[3] < 0) throw new RangeError('The radius provided is negative.')
        ops.push(['e', ...v, !!ccw])
      },
      arcTo(x1, y1, x2, y2, r) { const v = [x1, y1, x2, y2, r].map(num); if (finite(...v)) ops.push(['at', ...v]) },
      rect(x, y, w, h) { const v = [x, y, w, h].map(num); if (finite(...v)) ops.push(['r', ...v]) },
      roundRect(x, y, w, h, radii = 0) {
        const v = [x, y, w, h].map(num)
        if (!finite(...v)) return
        const list = (Array.isArray(radii) ? radii : [radii]).map((q) => (typeof q === 'object' ? num(q.x) : num(q)))
        ops.push(['rr', ...v, list])
      },

      fill(a, b) { ops.push(['f', typeof a === 'string' ? a : b === 'evenodd' ? 'evenodd' : 'nonzero']) },
      stroke() { ops.push(['s']) },
      clip(a, b) { ops.push(['clip', typeof a === 'string' ? a : b === 'evenodd' ? 'evenodd' : 'nonzero']) },
      fillRect(x, y, w, h) { const v = [x, y, w, h].map(num); if (finite(...v)) ops.push(['fr', ...v]) },
      strokeRect(x, y, w, h) { const v = [x, y, w, h].map(num); if (finite(...v)) ops.push(['sr', ...v]) },
      clearRect(x, y, w, h) { const v = [x, y, w, h].map(num); if (finite(...v)) ops.push(['cr', ...v]) },

      fillText(t, x, y, max) { x = num(x); y = num(y); if (finite(x, y)) ops.push(['ft', String(t), x, y, max === undefined ? null : num(max)]) },
      strokeText(t, x, y, max) { x = num(x); y = num(y); if (finite(x, y)) ops.push(['stt', String(t), x, y, max === undefined ? null : num(max)]) },
      measureText(t) {
        const m = JSON.parse(k.measure(state.font, String(t)))
        return {
          width: m.width,
          actualBoundingBoxLeft: 0,
          actualBoundingBoxRight: m.width,
          actualBoundingBoxAscent: m.ascent,
          actualBoundingBoxDescent: m.descent,
          fontBoundingBoxAscent: m.ascent,
          fontBoundingBoxDescent: m.descent,
        }
      },

      setLineDash(list) {
        if (!Array.isArray(list)) return
        const v = list.map(num)
        if (!v.every((x) => Number.isFinite(x) && x >= 0)) return
        state.dash = v.length % 2 ? v.concat(v) : v
        ops.push(['dash', state.dash])
      },
      getLineDash() { return state.dash.slice() },

      createLinearGradient(x0, y0, x1, y1) {
        const id = nextGradient++
        ops.push(['lg', id, ...[x0, y0, x1, y1].map(num)])
        return new CanvasGradient(id)
      },
      createRadialGradient(x0, y0, r0, x1, y1, r1) {
        const id = nextGradient++
        ops.push(['rg', id, ...[x0, y0, r0, x1, y1, r1].map(num)])
        return new CanvasGradient(id)
      },
      createConicGradient(angle, x, y) {
        const id = nextGradient++
        ops.push(['cg', id, ...[angle, x, y].map(num)])
        return new CanvasGradient(id)
      },
      createPattern() { return null },

      createImageData(w, h) {
        if (typeof w === 'object') return new ImageData(w.width, w.height)
        return new ImageData(Math.abs(Math.floor(w)), Math.abs(Math.floor(h)))
      },
      getImageData(x, y, w, h) {
        flush()
        x = Math.floor(num(x)); y = Math.floor(num(y)); w = Math.floor(num(w)); h = Math.floor(num(h))
        const bytes = k.read(x, y, w, h)
        return new ImageData(new Uint8ClampedArray(bytes.buffer, bytes.byteOffset, bytes.length), w, h)
      },
      putImageData(img, dx, dy, sx = 0, sy = 0, sw = img.width, sh = img.height) {
        flush()
        const d = img.data
        k.write(new Int8Array(d.buffer, d.byteOffset, d.length), img.width, img.height,
          Math.floor(num(dx)), Math.floor(num(dy)), Math.floor(num(sx)), Math.floor(num(sy)), Math.floor(num(sw)), Math.floor(num(sh)))
      },
      drawImage(src, ...a) {
        // Only the face's own canvas can be drawn (glitch.js copies itself with an offset).
        if (src !== canvas && src !== ctx) return
        flush()
        const v = a.map(num)
        if (v.length === 2) ops.push(['di', 0, 0, size, size, v[0], v[1], size, size])
        else if (v.length === 4) ops.push(['di', 0, 0, size, size, v[0], v[1], v[2], v[3]])
        else if (v.length === 8) ops.push(['di', ...v])
        flush()
      },
      isPointInPath() { return false },
      isPointInStroke() { return false },
    })
    return ctx
  }

  // env.random / env.noise, as web/src/lib/faces/env.ts.
  function seededRandom(seed) {
    let h = 1779033703
    for (const ch of String(seed)) h = Math.imul(h ^ ch.charCodeAt(0), 3432918353) >>> 0
    let a = h || 1
    return () => {
      a = (a + 0x6d2b79f5) >>> 0
      let t = a
      t = Math.imul(t ^ (t >>> 15), t | 1)
      t ^= t + Math.imul(t ^ (t >>> 7), t | 61)
      return ((t ^ (t >>> 14)) >>> 0) / 4294967296
    }
  }
  function makeNoise(random) {
    const perm = Uint8Array.from({ length: 256 }, (_, i) => i)
    for (let i = 255; i > 0; i--) {
      const j = Math.floor(random() * (i + 1))
      ;[perm[i], perm[j]] = [perm[j], perm[i]]
    }
    const grads = Array.from({ length: 256 }, () => {
      const a = random() * Math.PI * 2
      return [Math.cos(a), Math.sin(a)]
    })
    const fade = (t) => t * t * t * (t * (t * 6 - 15) + 10)
    const dot = (ix, iy, x, y) => {
      const g = grads[perm[(perm[ix & 255] + iy) & 255]]
      return g[0] * (x - ix) + g[1] * (y - iy)
    }
    return (x, y) => {
      const x0 = Math.floor(x)
      const y0 = Math.floor(y)
      const u = fade(x - x0)
      const v = fade(y - y0)
      const a = dot(x0, y0, x, y) + u * (dot(x0 + 1, y0, x, y) - dot(x0, y0, x, y))
      const b = dot(x0, y0 + 1, x, y) + u * (dot(x0 + 1, y0 + 1, x, y) - dot(x0, y0 + 1, x, y))
      return (a + v * (b - a)) * 1.4
    }
  }

  let face = null
  let draw = null
  globalThis.__face = {
    attach(mod) {
      face = mod.face
      draw = mod.default
      globalThis.__faceJson = face === undefined ? 'null' : JSON.stringify(face)
      globalThis.__hasDraw = typeof draw === 'function'
    },
    // One render, as render.worker.ts: black background, then draw(ctx, env).
    async render(size, settings, nowMs, data) {
      const ctx = makeContext(size)
      ctx.fillStyle = '#000'
      ctx.fillRect(0, 0, size, size)
      ctx.fillStyle = '#000000'
      const seed = `${face.id}:${settings.seed ?? ''}`
      const env = {
        size,
        settings,
        now: new Date(nowMs),
        random: seededRandom(seed),
        noise: makeNoise(seededRandom(`${seed}:noise`)),
        // Our extension: live data published by phone apps (weather, fishing, …).
        data,
      }
      await draw(ctx, env)
      flush()
    },
  }
})()
