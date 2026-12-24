"""Dibuja en PNG los datos de la carátula de pesca (companion/faces/js/fishing.js) para mandarlos por chat.

Mismo acomodo y colores que la carátula; en el hueco del reloj va `title` y `subtitle`.
Las flechas, el punto y la luna se dibujan: la fuente no trae esos símbolos.
"""
import io
import math
from datetime import datetime, timezone

from PIL import Image, ImageDraw, ImageFont

from fishing_data import jround

SIZE, C, SAFE_R = 466, 233, 200
S = 2  # se dibuja al doble para que se vea nítido en el teléfono
FONTS = ("/usr/share/fonts/truetype/roboto/unhinted/RobotoTTF/Roboto-Bold.ttf", "arialbd.ttf", "DejaVuSans-Bold.ttf")
WHITE, GREY, DIM, ACCENT, WARM = "#ffffff", "#cbd5e1", "#64748b", "#22d3ee", "#facc15"
SYNODIC = 29.530588853
REF_NEW_MOON = datetime(2000, 1, 6, 18, 14, tzinfo=timezone.utc)

_fonts = {}


def font(px):
    if px not in _fonts:
        for name in FONTS:
            try:
                _fonts[px] = ImageFont.truetype(name, px * S)
                break
            except OSError:
                continue
        else:
            raise OSError("no hay ninguna fuente: instala fonts-roboto-unhinted")
    return _fonts[px]


def moon(at):
    """(fase 0–1, % iluminado) en la fecha `at`."""
    phase = ((at - REF_NEW_MOON).total_seconds() / 86400 % SYNODIC) / SYNODIC
    return phase, jround((1 - math.cos(2 * math.pi * phase)) / 2 * 100)


def safe_width(y):
    return 2 * math.sqrt(max(0, SAFE_R**2 - (y - C) ** 2))


class Canvas:
    def __init__(self):
        self.img = Image.new("RGB", (SIZE * S, SIZE * S))
        self.d = ImageDraw.Draw(self.img, "RGBA")

    def poly(self, points, color):
        self.d.polygon([(x * S, y * S) for x, y in points], fill=color)

    def line(self, points, color, width=2):
        self.d.line([(x * S, y * S) for x, y in points], fill=color, width=width * S)

    def circle(self, x, y, r, fill=None, outline=None):
        self.d.ellipse([(x - r) * S, (y - r) * S, (x + r) * S, (y + r) * S], fill=fill, outline=outline, width=2 * S)

    def width(self, text, px):
        return font(px).getlength(text) / S

    def text(self, x, y, text, px, color, anchor="mm"):
        self.d.text((x * S, y * S), text, font=font(px), fill=color, anchor=anchor)

    def fit(self, text, width, big, small):
        """(texto, px): baja la letra de `big` a `small` y, si aún no cabe, corta con «…»."""
        for px in range(big, small - 1, -1):
            if self.width(text, px) <= width:
                return text, px
        while len(text) > 1 and self.width(text + "…", small) > width:
            text = text[:-1]
        return text.rstrip() + "…", small

    def row(self, cx, y, parts):
        """Trozos en una línea centrada: (texto, px, color, hueco) o (función(x), ancho, None, hueco)."""
        widths = [p[1] if callable(p[0]) else self.width(p[0], p[1]) for p in parts]
        x = cx - (sum(widths) + sum(p[3] for p in parts[1:])) / 2
        for i, (what, px, color, gap) in enumerate(parts):
            x += gap if i else 0
            if callable(what):
                what(x + widths[i] / 2)
            else:
                self.text(x, y, what, px, color, "lm")
            x += widths[i]

    def arrow(self, cx, cy, trend, size, color):
        shape = [(0, -1), (0.8, 0), (0.32, 0), (0.32, 1), (-0.32, 1), (-0.32, 0), (-0.8, 0)]
        turn = {"up": lambda x, y: (x, y), "down": lambda x, y: (-x, -y)}.get(trend, lambda x, y: (-y, x))
        self.poly([(cx + a * size, cy + b * size) for a, b in (turn(x, y) for x, y in shape)], color)

    def moon(self, cx, cy, r, phase):
        self.circle(cx, cy, r, fill="#1f2937")
        k, side = math.cos(phase * 2 * math.pi), 1 if phase < 0.5 else -1
        angles = [math.pi * i / 24 - math.pi / 2 for i in range(25)]
        edge = [(cx + side * r * math.cos(a), cy + r * math.sin(a)) for a in angles]
        shade = [(cx + side * k * r * math.cos(a), cy + r * math.sin(a)) for a in reversed(angles)]
        self.poly(edge + shade, WARM)
        self.circle(cx, cy, r, outline=WARM)


def render(state, title, subtitle="", now=None):
    """PNG (bytes) de `state`, con la forma que publica companion/apps/fishing.js."""
    now = now or datetime.now(timezone.utc)
    c = Canvas()
    stops = [(0, (2, 6, 23)), (0.62, (4, 18, 31)), (1, (6, 42, 58))]
    for y in range(SIZE * S):
        f = y / (SIZE * S)
        (a, ca), (b, cb) = (stops[0], stops[1]) if f < stops[1][0] else (stops[1], stops[2])
        k = (f - a) / (b - a)
        c.d.line([(0, y), (SIZE * S, y)], fill=tuple(round(p + (q - p) * k) for p, q in zip(ca, cb)))
    for i in range(4):
        c.line([(x, 372 + i * 22 + math.sin(x / 34 + i * 1.7) * 5) for x in range(0, SIZE + 6, 6)],
               (34, 211, 238, round(255 * (0.08 + i * 0.03))))
    for a, b in (((82, 175), (384, 175)), ((C, 186), (C, 276)), ((96, 287), (370, 287))):
        c.line([a, b], (148, 163, 184, 89))

    text, px = c.fit(title, safe_width(95), 40, 20)
    c.text(C, 95, text, px, WHITE)
    if subtitle:
        text, px = c.fit(subtitle, safe_width(138), 20, 14)
        c.text(C, 138, text, px, GREY)

    left, right, col = C - 76, C + 76, 140
    c.text(left, 192, "PRESIÓN", 15, ACCENT)
    c.text(right, 192, "VIENTO", 15, ACCENT)
    w, t, sol = state.get("weather"), state.get("tactics"), state.get("solunar")
    if w:
        trend = w.get("pressure_trend")
        color = {"up": "#4ade80", "down": "#fb923c"}.get(trend, ACCENT)
        c.row(left, 228, [(str(jround(w["pressure_hpa"])), 36, WHITE, 0), ("hPa", 16, GREY, 4),
                          (lambda x: c.arrow(x, 229, trend, 10, color), 24, None, 4)])
        c.text(left, 264, *c.fit(w.get("trend_label") or "", col, 18, 14), GREY)
        wind = f"{jround(w['wind_kmh'])} km/h"
        c.row(right, 228, [(wind, 24 if c.width(wind, 30) > col - 40 else 30, WARM, 0),
                           (w.get("wind_cardinal") or "", 18, ACCENT, 6)])
        c.text(right, 264, f"{jround(w['temp_c'])}°C", 26, WHITE)
    else:
        c.text(left, 232, "—", 22, DIM)
        c.text(right, 232, "—", 22, DIM)

    if sol and sol.get("state") != "none" and sol.get("label"):
        inside = sol["state"] in ("major", "minor")
        text, px = c.fit(sol["label"].replace("PRÓX. ", ""), safe_width(287) - 56, 14, 13)
        half = c.width(text, px) / 2 + 12
        c.d.rounded_rectangle([(C - half) * S, 276 * S, (C + half) * S, 298 * S], 11 * S,
                              fill={"major": "#4ade80", "minor": "#a3e635"}.get(sol["state"], "#1e293b"))
        c.text(C, 287, text, px, "#052e16" if inside else WARM if sol["state"] == "soon" else GREY)

    if t:
        color = t.get("color") or WARM
        text, px = c.fit(f"{t['activity']} · {t['tactic']}", safe_width(318) - 60, 20, 15)
        c.row(C, 318, [(lambda x: c.circle(x, 318, 5, fill=color), 10, None, 0), (text, px, color, 7)])
    else:
        c.text(C, 318, "Sin datos del clima", 17, "#94a3b8")

    phase, pct = moon(now)
    c.row(C, 354, [(lambda x: c.moon(x, 354, 12, phase), 24, None, 0), (f"{pct}%", 20, WHITE, 8),
                   ("·", 20, DIM, 14),
                   (f"{state['today']} cap." if "today" in state else state.get("moon_name") or "", 20, WHITE, 14)])
    if state.get("lure"):
        c.text(C, 390, *c.fit(state["lure"], safe_width(390) - 8, 22, 14), "#fef08a")
    if w and w.get("sunrise") and w.get("sunset"):
        c.row(C, 418, [(lambda x: c.arrow(x, 418, "up", 7, "#fbbf24"), 12, None, 0), (w["sunrise"], 16, "#e2e8f0", 3),
                       (lambda x: c.arrow(x, 418, "down", 7, "#fb923c"), 12, None, 14), (w["sunset"], 16, "#e2e8f0", 3)])
    out = io.BytesIO()
    c.img.save(out, "PNG", optimize=True)
    return out.getvalue()
