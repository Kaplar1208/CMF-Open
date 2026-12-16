"""Generador de carátula dinámica 466x466 para CMF Watch 3 Pro (pesca y clima)."""

from __future__ import annotations

import argparse
import asyncio
import sys
from datetime import datetime
from pathlib import Path
from typing import Any

from PIL import Image, ImageDraw, ImageFont

_DIR = Path(__file__).resolve().parent
if str(_DIR) not in sys.path:
    sys.path.insert(0, str(_DIR))

import weather  # noqa: E402

SIZE = 466
CENTER = SIZE // 2  # 233
SAFE_RADIUS = 205

# Colores AMOLED de alto contraste
BLACK = (0, 0, 0)
WHITE = (255, 255, 255)
YELLOW = (255, 220, 60)
CYAN = (0, 215, 255)
GREEN = (80, 235, 130)
AMBER = (255, 165, 50)
MUTED = (140, 160, 175)
DIVIDER = (55, 65, 75)

DAYS_ES = ("LUN", "MAR", "MIÉ", "JUE", "VIE", "SÁB", "DOM")
MONTHS_ES = ("ENE", "FEB", "MAR", "ABR", "MAY", "JUN", "JUL", "AGO", "SEP", "OCT", "NOV", "DIC")

_BOLD_FONT_CANDIDATES = (
    "C:/Windows/Fonts/segoeuib.ttf",
    "C:/Windows/Fonts/arialbd.ttf",
    "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
    "/usr/share/fonts/truetype/liberation/LiberationSans-Bold.ttf",
    "DejaVuSans-Bold.ttf",
    "arialbd.ttf",
)

_REGULAR_FONT_CANDIDATES = (
    "C:/Windows/Fonts/segoeui.ttf",
    "C:/Windows/Fonts/arial.ttf",
    "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
    "/usr/share/fonts/truetype/liberation/LiberationSans-Regular.ttf",
    "DejaVuSans.ttf",
    "arial.ttf",
)


def _load_font(size: int, *, bold: bool = False) -> ImageFont.FreeTypeFont | ImageFont.ImageFont:
    candidates = _BOLD_FONT_CANDIDATES if bold else _REGULAR_FONT_CANDIDATES
    for candidate in candidates:
        try:
            return ImageFont.truetype(candidate, size=size)
        except OSError:
            continue
    return ImageFont.load_default(size=size)


def _draw_trend_arrow(draw: ImageDraw.ImageDraw, cx: int, cy: int, trend: str, size: int = 13) -> None:
    """Dibuja la flecha de tendencia como polígono para garantizar renderizado en cualquier fuente."""
    if trend == "up":
        pts = [
            (cx, cy - size),
            (cx + size - 1, cy + 1),
            (cx + 4, cy + 1),
            (cx + 4, cy + size),
            (cx - 4, cy + size),
            (cx - 4, cy + 1),
            (cx - size + 1, cy + 1),
        ]
        draw.polygon(pts, fill=GREEN)
    elif trend == "down":
        pts = [
            (cx, cy + size),
            (cx + size - 1, cy - 1),
            (cx + 4, cy - 1),
            (cx + 4, cy - size),
            (cx - 4, cy - size),
            (cx - 4, cy - 1),
            (cx - size + 1, cy - 1),
        ]
        draw.polygon(pts, fill=AMBER)
    else:
        pts = [
            (cx + size, cy),
            (cx + 1, cy - size + 2),
            (cx + 1, cy - 4),
            (cx - size, cy - 4),
            (cx - size, cy + 4),
            (cx + 1, cy + 4),
            (cx + 1, cy + size - 2),
        ]
        draw.polygon(pts, fill=CYAN)


def _draw_moon_icon(draw: ImageDraw.ImageDraw, cx: int, cy: int, radius: int, illum_pct: int, name: str) -> None:
    """Dibuja un icono simple de fase lunar en alto contraste."""
    bbox = (cx - radius, cy - radius, cx + radius, cy + radius)
    draw.ellipse(bbox, outline=YELLOW, width=2, fill=BLACK)
    if illum_pct >= 92:
        draw.ellipse(bbox, fill=YELLOW)
    elif illum_pct > 8:
        # Media luna iluminada (derecha en creciente, izquierda en menguante)
        frac = illum_pct / 100.0
        inner_rx = max(1, int(radius * abs(1.0 - 2.0 * frac)))
        if name == "Menguante":
            draw.pieslice(bbox, start=90, end=270, fill=YELLOW)
            if frac < 0.5:
                draw.ellipse((cx - inner_rx, cy - radius + 1, cx + inner_rx, cy + radius - 1), fill=BLACK)
            else:
                draw.ellipse((cx - inner_rx, cy - radius + 1, cx + inner_rx, cy + radius - 1), fill=YELLOW)
        else:
            draw.pieslice(bbox, start=270, end=90, fill=YELLOW)
            if frac < 0.5:
                draw.ellipse((cx - inner_rx, cy - radius + 1, cx + inner_rx, cy + radius - 1), fill=BLACK)
            else:
                draw.ellipse((cx - inner_rx, cy - radius + 1, cx + inner_rx, cy + radius - 1), fill=YELLOW)
        draw.ellipse(bbox, outline=YELLOW, width=2)


def _apply_safe_mask(img: Image.Image, radius: int = SAFE_RADIUS) -> Image.Image:
    """Garantiza que ningún píxel salga del radio de seguridad circular."""
    mask = Image.new("L", img.size, 0)
    ImageDraw.Draw(mask).ellipse(
        (CENTER - radius, CENTER - radius, CENTER + radius, CENTER + radius),
        fill=255,
    )
    black = Image.new("RGB", img.size, BLACK)
    return Image.composite(img, black, mask)


def render(weather_dict: dict[str, Any] | None, now: datetime | None = None) -> Image.Image:
    """Renderiza la carátula 466x466 con datos meteorológicos y lunares (sin red).

    Deja libre la zona superior (y ≈ 60-170) donde el firmware dibuja la hora nativa.
    """
    dt = now or datetime.now().astimezone()
    img = Image.new("RGB", (SIZE, SIZE), BLACK)
    draw = ImageDraw.Draw(img)

    font_date = _load_font(18, bold=True)
    font_label = _load_font(16, bold=True)
    font_big = _load_font(44, bold=True)
    font_med = _load_font(30, bold=True)
    font_unit = _load_font(22, bold=True)
    font_moon = _load_font(22, bold=True)
    font_small = _load_font(16, bold=True)

    # Fecha pequeña en el borde superior (fuera de la franja y 60-170 del reloj nativo)
    date_str = f"{DAYS_ES[dt.weekday()]} {dt.day:02d} {MONTHS_ES[dt.month - 1]}"
    draw.text((CENTER, 46), date_str, font=font_date, fill=MUTED, anchor="mm")

    # Separador horizontal debajo de la zona de la hora nativa
    draw.line((72, 182, SIZE - 72, 182), fill=DIVIDER, width=2)
    # Separador vertical central entre presión (izq) y viento/temp (der)
    draw.line((CENTER, 198, CENTER, 332), fill=DIVIDER, width=2)

    w = weather_dict or {}
    has_data = weather_dict is not None
    stale = (not has_data) or bool(w.get("stale", False))

    # --- Bloque izquierdo: Presión barométrica + flecha ---
    left_cx = 136
    draw.text((left_cx, 204), "PRESIÓN", font=font_label, fill=CYAN, anchor="mm")

    if has_data and w.get("pressure_hpa") is not None:
        p_val = f"{round(float(w['pressure_hpa']))}"
        trend = str(w.get("pressure_trend", "steady"))
    else:
        p_val = "----"
        trend = "steady"

    draw.text((left_cx, 248), p_val, font=font_big, fill=WHITE, anchor="mm")
    draw.text((left_cx - 18, 298), "hPa", font=font_unit, fill=YELLOW, anchor="mm")
    _draw_trend_arrow(draw, left_cx + 30, 298, trend, size=12)

    # --- Bloque derecho: Viento + cardinal y Temperatura ---
    right_cx = 330
    draw.text((right_cx, 204), "VIENTO", font=font_label, fill=CYAN, anchor="mm")

    if has_data and w.get("wind_kmh") is not None:
        wind_str = f"{round(float(w['wind_kmh']))} km/h"
        wind_dir = str(w.get("wind_cardinal", ""))
    else:
        wind_str = "-- km/h"
        wind_dir = ""

    draw.text((right_cx, 238), wind_str, font=font_med, fill=YELLOW, anchor="mm")
    if wind_dir:
        draw.text((right_cx, 270), wind_dir, font=font_unit, fill=CYAN, anchor="mm")

    if has_data and w.get("temp_c") is not None:
        temp_str = f"{round(float(w['temp_c']))}°C"
    else:
        temp_str = "--°C"
    draw.text((right_cx, 308), temp_str, font=font_med, fill=WHITE, anchor="mm")

    # Separador inferior
    draw.line((88, 344, SIZE - 88, 344), fill=DIVIDER, width=2)

    # --- Parte inferior: Fase lunar ---
    if has_data and w.get("moon_pct") is not None:
        moon_pct = int(w["moon_pct"])
        moon_name = str(w.get("moon_name", ""))
    else:
        moon_pct, moon_name = weather.moon_phase(dt)

    _draw_moon_icon(draw, CENTER - 82, 372, radius=12, illum_pct=moon_pct, name=moon_name)
    draw.text((CENTER + 12, 372), f"Luna {moon_pct}%", font=font_moon, fill=YELLOW, anchor="mm")
    draw.text((CENTER, 398), moon_name, font=font_small, fill=CYAN, anchor="mm")

    if stale:
        # Indicador compacto dentro del radio 205 (y=418 -> dy=185, semiancho ≈ 88 px)
        draw.text((CENTER, 420), "SIN RED", font=font_small, fill=AMBER, anchor="mm")

    return _apply_safe_mask(img, SAFE_RADIUS)


def build_watchface(
    img: Image.Image,
    out_dir: Path,
) -> tuple[Path, Path, Path]:
    """Guarda PNG fuente, compila fishing_face.bin y genera preview.png decodificado."""
    from cmfkit.watchface import photo

    out_dir.mkdir(parents=True, exist_ok=True)
    png_path = out_dir / "fishing_face.png"
    bin_path = out_dir / "fishing_face.bin"
    preview_path = out_dir / "preview.png"

    img.save(png_path)
    blob = photo.build(img)
    bin_path.write_bytes(blob)
    photo.parse(blob).full.save(preview_path)
    return png_path, bin_path, preview_path


async def install_watchface(
    bin_path: Path,
    *,
    sim: bool = False,
    address: str | None = None,
    style: int = 0,
    x: int = 56,
    y: int = 77,
    color: str = "FFFF",
) -> None:
    """Instala el .bin en el reloj real o en el simulador usando la API de cmfkit."""
    from cmfkit.cli import cmd_watchface_install

    ns = argparse.Namespace(
        file=str(bin_path),
        sim=sim,
        address=address,
        style=style,
        x=x,
        y=y,
        color=color,
    )
    await cmd_watchface_install(ns)


def build_parser(cfg: dict[str, Any]) -> argparse.ArgumentParser:
    wf_cfg = cfg.get("watchface", {})
    p = argparse.ArgumentParser(description="Genera y sube la carátula dinámica de pesca para CMF Watch 3 Pro.")
    p.add_argument("--preview", action="store_true", help="Genera PNG, .bin y preview.png localmente")
    p.add_argument("--push", action="store_true", help="Instala la carátula en el reloj (o en --sim)")
    p.add_argument("--sim", action="store_true", help="Usa el simulador de cmfkit al instalar")
    p.add_argument("--address", default=None, help="Dirección BLE del reloj")
    p.add_argument("--style", type=int, default=int(wf_cfg.get("style", 0)), help="Estilo del reloj nativo (0-4)")
    p.add_argument("--x", type=int, default=int(wf_cfg.get("x", 56)), help="Posición X del reloj nativo")
    p.add_argument("--y", type=int, default=int(wf_cfg.get("y", 77)), help="Posición Y del reloj nativo")
    p.add_argument("--color", default=str(wf_cfg.get("color", "FFFF")), help="Color RGB565 hex del reloj nativo")
    p.add_argument("--out-dir", type=Path, default=_DIR / "out", help="Directorio de salida")
    p.add_argument("--config", type=Path, default=_DIR / "config.json", help="Ruta a config.json")
    return p


def main(argv: list[str] | None = None) -> None:
    # Primero pre-leemos --config si se pasó para los defaults de watchface
    pre = argparse.ArgumentParser(add_help=False)
    pre.add_argument("--config", type=Path, default=_DIR / "config.json")
    pre_args, _ = pre.parse_known_args(argv)
    cfg = weather.load_config(pre_args.config)

    args = build_parser(cfg).parse_args(argv)
    wdata = weather.get_weather(cfg)
    img = render(wdata)
    png_path, bin_path, preview_path = build_watchface(img, args.out_dir)

    print(f"PNG generado:     {png_path}")
    print(f"Binario generado: {bin_path} ({bin_path.stat().st_size} bytes)")
    print(f"Preview generado: {preview_path}")

    if args.push:
        asyncio.run(
            install_watchface(
                bin_path,
                sim=args.sim,
                address=args.address,
                style=args.style,
                x=args.x,
                y=args.y,
                color=args.color,
            )
        )


if __name__ == "__main__":
    main()
