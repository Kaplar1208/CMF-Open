// Intl.DateTimeFormat, Intl.NumberFormat and Date/Number#toLocale* for QuickJS, shared by
// apps (prelude.js) and faces (face-prelude.js). Dates are formatted in Kotlin (DateFormat.kt):
// `__host` must have fmtDate(epochMs, locale, optsJson, kind), zoneOk(id) and zone().
;(() => {
  const host = globalThis.__host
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
})()
