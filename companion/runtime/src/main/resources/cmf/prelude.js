// Host prelude for cmfkit watch apps running in QuickJS.
// Mirrors web/src/lib/apps/sandbox.worker.ts: the same `watch` object and handler calls.
// `__host` is defined from Kotlin (AppHost.kt) before this file runs.
;(() => {
  const host = globalThis.__host
  const str = (v) => (typeof v === 'string' ? v : v === undefined ? '' : String(v))
  const show = (v) => {
    if (typeof v === 'string') return v
    if (v instanceof Error) return `${v.name}: ${v.message}`
    try { return JSON.stringify(v) } catch { return String(v) }
  }

  // ---- timers -------------------------------------------------------------------------
  // QuickJS has no event loop of its own: a timer is a Kotlin `delay`. Pending timers
  // keep the current handler call open until they fire (morse.js awaits them anyway).
  let nextTimer = 1
  const live = new Set()
  globalThis.setTimeout = (fn, ms = 0, ...args) => {
    const id = nextTimer++
    live.add(id)
    host.sleep(Math.max(0, Number(ms) || 0)).then(() => {
      if (live.delete(id) && typeof fn === 'function') fn(...args)
    })
    return id
  }
  globalThis.clearTimeout = (id) => { live.delete(id) }
  globalThis.setInterval = () => { throw new Error('setInterval is not supported; use tickInterval') }
  globalThis.clearInterval = globalThis.clearTimeout

  // ---- console ------------------------------------------------------------------------
  const logAt = (level) => (...a) => host.log(level, a.map(show).join(' '))
  globalThis.console = { log: logAt('info'), info: logAt('info'), debug: logAt('debug'), warn: logAt('warn'), error: logAt('error') }

  // ---- TextEncoder / TextDecoder (UTF-8 only) -----------------------------------------
  class TextEncoder {
    get encoding() { return 'utf-8' }
    encode(input = '') {
      const s = str(input)
      const out = []
      for (const ch of s) {
        let c = ch.codePointAt(0)
        if (c >= 0xd800 && c <= 0xdfff) c = 0xfffd
        if (c < 0x80) out.push(c)
        else if (c < 0x800) out.push(0xc0 | (c >> 6), 0x80 | (c & 63))
        else if (c < 0x10000) out.push(0xe0 | (c >> 12), 0x80 | ((c >> 6) & 63), 0x80 | (c & 63))
        else out.push(0xf0 | (c >> 18), 0x80 | ((c >> 12) & 63), 0x80 | ((c >> 6) & 63), 0x80 | (c & 63))
      }
      return new Uint8Array(out)
    }
  }
  class TextDecoder {
    get encoding() { return 'utf-8' }
    decode(bytes) {
      if (!bytes) return ''
      const b = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes.buffer ?? bytes)
      let s = ''
      for (let i = 0; i < b.length; ) {
        const x = b[i]
        let c, n
        if (x < 0x80) { c = x; n = 1 }
        else if (x >> 5 === 6) { c = x & 31; n = 2 }
        else if (x >> 4 === 14) { c = x & 15; n = 3 }
        else if (x >> 3 === 30) { c = x & 7; n = 4 }
        else { s += '�'; i++; continue }
        if (i + n > b.length) { s += '�'; break }
        for (let k = 1; k < n; k++) c = (c << 6) | (b[i + k] & 63)
        s += String.fromCodePoint(c)
        i += n
      }
      return s
    }
  }
  globalThis.TextEncoder = TextEncoder
  globalThis.TextDecoder = TextDecoder

  // ---- Intl.DateTimeFormat and Date#toLocale* (formatting done in Kotlin, java.time) ---
  const localeOf = (l) => (Array.isArray(l) ? l[0] : l) ?? ''
  class DateTimeFormat {
    constructor(locale, opts) {
      this._l = localeOf(locale)
      this._o = Object.assign({}, opts || {})
      if (this._o.timeZone !== undefined && !host.zoneOk(String(this._o.timeZone))) {
        throw new RangeError(`Invalid time zone specified: ${this._o.timeZone}`)
      }
    }
    format(d) {
      const t = d === undefined ? Date.now() : +new Date(d)
      return host.fmtDate(t, this._l, JSON.stringify(this._o), 'date')
    }
    resolvedOptions() {
      return Object.assign({ locale: this._l || 'en-US', timeZone: host.zone() }, this._o)
    }
  }
  const NumberFormat = class {
    constructor(locale, opts) { this._o = opts || {} }
    format(n) { return groupNumber(n, this._o) }
  }
  globalThis.Intl = { DateTimeFormat, NumberFormat }
  const fmt = (kind) => function (locale, opts) {
    return host.fmtDate(+this, localeOf(locale), JSON.stringify(opts || {}), kind)
  }
  Date.prototype.toLocaleString = fmt('both')
  Date.prototype.toLocaleDateString = fmt('date')
  Date.prototype.toLocaleTimeString = fmt('time')

  function groupNumber(n, o = {}) {
    const x = Number(n)
    if (!Number.isFinite(x)) return String(x)
    const max = o.maximumFractionDigits ?? 3
    const min = o.minimumFractionDigits ?? 0
    let [int, frac = ''] = Math.abs(x).toFixed(max).split('.')
    frac = frac.replace(/0+$/, '')
    while (frac.length < min) frac += '0'
    int = int.replace(/\B(?=(\d{3})+(?!\d))/g, ',')
    return (x < 0 ? '-' : '') + int + (frac ? '.' + frac : '')
  }
  Number.prototype.toLocaleString = function (locale, opts) { return groupNumber(this, opts) }

  // ---- fetch (only with permissions: ['network']; checked in Kotlin) -------------------
  class Response {
    constructor(r) {
      this.status = r.status
      this.statusText = r.statusText || ''
      this.ok = r.status >= 200 && r.status < 300
      this.url = r.url
      const h = r.headers || {}
      this.headers = { get: (k) => h[String(k).toLowerCase()] ?? null, has: (k) => String(k).toLowerCase() in h }
      this._body = r.body
    }
    async text() { return this._body }
    async json() { return JSON.parse(this._body) }
  }
  globalThis.fetch = async (input, init = {}) => {
    const url = typeof input === 'string' ? input : input && input.url
    const headers = {}
    const h = init.headers
    if (h) {
      if (typeof h.forEach === 'function' && !Array.isArray(h)) h.forEach((v, k) => { headers[k] = String(v) })
      else for (const [k, v] of Array.isArray(h) ? h : Object.entries(h)) headers[k] = String(v)
    }
    const body = init.body === undefined || init.body === null ? null : str(init.body)
    const raw = await host.fetch(str(url), JSON.stringify({ method: init.method || 'GET', headers, body }))
    const r = JSON.parse(raw)
    if (r.error) throw new TypeError(`fetch failed: ${r.error}`)
    return new Response(r)
  }

  // ---- watch object (same surface as sandbox.worker.ts) ---------------------------------
  let store = {}
  const rows = (list) =>
    (Array.isArray(list) ? list : []).map((r) =>
      typeof r === 'string' ? [r, ''] : Array.isArray(r) ? [str(r[0]), str(r[1])] : [str(r && r.name), str(r && r.detail)],
    )
  const screen = (kind, args) => host.screen(kind, JSON.stringify(args))
  const watch = {
    settings: {},
    status: (line1, line2 = '', opts = {}) => screen('status', [str(line1), str(line2), opts.playing !== false]),
    card: (title, body = '') => screen('card', [str(title), str(body)]),
    ticker: (value, tempC = 20) => {
      const t = Math.round(Number(tempC))
      return screen('ticker', [str(value), Number.isFinite(t) ? t : 0])
    },
    menu: (list) => screen('menu', rows(list)),
    buzz: () => screen('buzz', []),
    storage: {
      get: (key, fallback) => (Object.prototype.hasOwnProperty.call(store, key) ? store[key] : fallback),
      set: (key, value) => {
        const json = JSON.stringify(value)
        if (json === undefined) { delete store[key]; host.storageSet(String(key), '') }
        else { store[key] = JSON.parse(json); host.storageSet(String(key), json) }
      },
    },
    log: (...a) => host.log('info', a.map(show).join(' ')),
    exit: () => host.exit(),
  }
  // Store apps call these without checking they exist (stretch.js, journal.js, bpm.js).
  watch.vibrate = watch.buzz
  watch.notify = watch.card

  let app = null
  globalThis.__cmf = {
    attach(mod) {
      app = mod.default ?? {}
      const m = mod.manifest
      globalThis.__manifestJson = m === undefined ? 'null' : JSON.stringify(m)
    },
    // Settings and storage depend on manifest.id, so the host passes them after attach().
    configure(settings, saved) {
      // Not frozen, unlike the web worker: password.js, random-walk.js and tip-split.js write
      // to it and would throw. Changes stay in memory; they are not saved.
      watch.settings = Object.assign({}, settings)
      store = saved
    },
    // Runs one handler. Errors are reported, never thrown, so the queue keeps going.
    async call(name, args) {
      const fn = app && app[name]
      if (typeof fn !== 'function') return
      try {
        await fn.call(app, watch, ...args)
      } catch (e) {
        host.handlerError(name, e instanceof Error ? `${e.name}: ${e.message}${e.stack ? '\n' + e.stack : ''}` : show(e))
      }
    },
  }
})()
