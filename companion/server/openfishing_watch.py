#!/usr/bin/env python3
"""Recibe las capturas del reloj y las guarda en la base de OpenFishing.

La API de OpenFishing (v1.3.0) solo lee. Este servicio corre a su lado, sin modificarlo:
  POST …/catches  con  Authorization: Bearer <token de API de OpenFishing>  y una lista JSON
de capturas de companion/apps/fishing.js. Responde {"saved": [ids], "rejected": {id: motivo}}.
El id de la captura es la clave primaria: repetir un envío no la duplica. Solo stdlib.

El bot de Telegram (fishing_bot.py) usa el mismo servicio desde esta máquina, con una clave
interna en vez del token de cada quien: «Authorization: Bot <clave>» y «X-User: <usuario>».
Además de mandar capturas puede pedir GET /lures y GET /catches (las últimas 10). Lo que llega por el proxy no puede usar esa clave.

Uso: openfishing_watch.py <openfishing.db> [puerto [archivo-clave-del-bot]]   (escucha solo en 127.0.0.1)
"""
import hmac
import json
import math
import re
import sqlite3
import sys
import time
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

MAX_BODY = 1_000_000
UUID = re.compile(r"[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}", re.I)
SPECIES = "Sin especificar"  # OpenFishing la pide y el reloj no la pregunta: se completa allá
TREND = {"up": "sube", "down": "baja", "steady": "estable"}
WINDOW = {"major": "ventana mayor", "minor": "ventana menor"}


def number(v):
    ok = isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v)
    return v if ok else None


def text(v, limit=120):
    return " ".join(v.split())[:limit] if isinstance(v, str) else ""


def notes_of(c, lure_found):
    """Lo que OpenFishing no tiene en columnas: clima, luna y ventana solunar."""
    out = []
    if text(c.get("lure")) and not lure_found:
        out.append(f"Señuelo: {text(c['lure'])}")
    if number(c.get("pressure_hpa")) is not None:
        trend = TREND.get(c.get("pressure_trend"))
        out.append(f"{c['pressure_hpa']:g} hPa" + (f" ({trend})" if trend else ""))
    if number(c.get("wind_kmh")) is not None:
        out.append(f"viento {c['wind_kmh']:g} km/h")
    if number(c.get("temp_c")) is not None:
        out.append(f"{c['temp_c']:g} °C")
    if text(c.get("moon_phase")):
        out.append(f"luna {text(c['moon_phase'], 40)}")
    if c.get("solunar_window") in WINDOW:
        out.append(WINDOW[c["solunar_window"]])
    return " · ".join(["Desde Telegram" if c.get("source") == "telegram" else "Desde el reloj", *out])


def lures_of(db, user_id):
    """Señuelos en uso (sin perdidos ni accesorios), favoritos primero."""
    rows = db.execute("select id, name, color from lure where user_id=? and coalesce(lost,0)=0 and coalesce(type,'')<>'Accesorio'"
                      " order by coalesce(favourite,0) desc, lure_number", (user_id,)).fetchall()
    tags = {}
    for lure, name in db.execute("select lure_id, name from tag"):
        tags.setdefault(lure, []).append(name)
    return [{"id": i, "name": " ".join(filter(None, (n, c))), "tags": tags.get(i, [])} for i, n, c in rows]


def last_catches(db, user_id):
    rows = db.execute("select c.caught_at, c.species, c.presentation, c.notes, l.name, l.color from fish_catch c"
                      " left join lure l on l.id=c.lure_id where c.user_id=? order by c.caught_at desc limit 10", (user_id,))
    out = []
    for at, species, rig, notes, name, color in rows:
        typed = re.search(r"Señuelo: ([^·]+)", notes or "")
        out.append({"at": at, "species": None if species == SPECIES else species, "rig": rig,
                    "lure": " ".join(filter(None, (name, color))) or (typed.group(1).strip() if typed else None)})
    return out


def save(db, user_id, catches):
    saved, rejected = [], {}
    lures = {r[0] for r in db.execute("select id from lure where user_id=?", (user_id,))}
    combos = [r[0] for r in db.execute("select id from combo where user_id=? limit 2", (user_id,))]
    combo = combos[0] if len(combos) == 1 else None  # con varios no se adivina
    now = int(time.time())
    for c in catches:
        cid = c.get("id") if isinstance(c, dict) else None
        if not isinstance(cid, str) or not UUID.fullmatch(cid):
            rejected[str(cid)[:60]] = "id no válido"
            continue
        try:
            at = datetime.fromisoformat(c["timestamp"])
            if at.tzinfo is None:
                raise ValueError
            at = int(at.timestamp())
        except (KeyError, TypeError, ValueError, OverflowError):
            rejected[cid] = "fecha no válida"
            continue
        lat, lon = number(c.get("lat")), number(c.get("lon"))
        if lat is None or lon is None or abs(lat) > 90 or abs(lon) > 180 or (lat == 0 and lon == 0):
            lat = lon = None
        lure = c.get("lure_id") if isinstance(c.get("lure_id"), str) and c["lure_id"] in lures else None
        db.execute(
            "insert into fish_catch (id, user_id, caught_at, species, lat, lng, notes, presentation,"
            " lure_id, combo_id, catch_and_release, created_at, updated_at)"
            " values (?,?,?,?,?,?,?,?,?,?,0,?,?) on conflict(id) do nothing",
            (cid, user_id, at, SPECIES, lat, lon, notes_of(c, lure), text(c.get("rig"), 40) or None,
             lure, combo, now, now),
        )
        saved.append(cid)
    return saved, rejected


class Handler(BaseHTTPRequestHandler):
    db_path = ""
    bot_key = ""
    timeout = 30

    def reply(self, status, body):
        data = json.dumps(body, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(data)
        self.close_connection = True

    def user(self, db):
        """Id del usuario que autoriza la petición, o None."""
        kind, _, key = self.headers.get("Authorization", "").partition(" ")
        key = key.strip()
        if kind == "Bearer" and key:
            row = db.execute("select id from user where api_token=? and disabled=0", (key,)).fetchone()
        elif self.is_bot(kind, key):
            row = db.execute("select id from user where username=? and disabled=0", (self.headers.get("X-User", ""),)).fetchone()
        else:
            row = None
        return row and row[0]

    def is_bot(self, kind, key):
        proxied = any(h in self.headers for h in ("X-Forwarded-For", "X-Forwarded-Host", "Forwarded"))
        return kind == "Bot" and bool(self.bot_key) and not proxied and hmac.compare_digest(key.encode(), self.bot_key.encode())

    def do_GET(self):
        kind, _, key = self.headers.get("Authorization", "").partition(" ")
        read = {"/lures": lures_of, "/catches": last_catches}.get(self.path)
        if not read or not self.is_bot(kind, key.strip()):
            return self.reply(404, {"error": "no existe"})
        db = sqlite3.connect(self.db_path, timeout=15)
        try:
            user = self.user(db)
            return self.reply(200, read(db, user)) if user else self.reply(401, {"error": "usuario no válido"})
        except sqlite3.Error as e:
            print(f"base: {e}", file=sys.stderr, flush=True)
            return self.reply(503, {"error": "base no disponible"})
        finally:
            db.close()

    def do_POST(self):
        if self.path.rstrip("/").rsplit("/", 1)[-1] != "catches":
            return self.reply(404, {"error": "no existe"})
        try:
            size = int(self.headers.get("Content-Length", ""))
        except ValueError:
            return self.reply(411, {"error": "falta Content-Length"})
        if not 0 < size <= MAX_BODY:
            return self.reply(413, {"error": "tamaño no válido"})
        db = sqlite3.connect(self.db_path, timeout=15)
        try:
            db.execute("pragma foreign_keys=on")
            user = self.user(db)
            if not user:
                return self.reply(401, {"error": "token no válido"})
            try:
                catches = json.loads(self.rfile.read(size))
            except ValueError:
                return self.reply(400, {"error": "JSON no válido"})
            if not isinstance(catches, list):
                return self.reply(400, {"error": "se espera una lista"})
            with db:
                saved, rejected = save(db, user, catches)
            print(f"guardadas {len(saved)}, rechazadas {len(rejected)}", flush=True)
            return self.reply(200, {"saved": saved, "rejected": rejected})
        except sqlite3.Error as e:
            print(f"base: {e}", file=sys.stderr, flush=True)
            return self.reply(503, {"error": "base no disponible"})
        finally:
            db.close()

    def log_message(self, *args):
        pass  # sin direcciones ni rutas en el registro


if __name__ == "__main__":
    Handler.db_path = sys.argv[1]
    if len(sys.argv) > 3:
        Handler.bot_key = Path(sys.argv[3]).read_text().strip()
    ThreadingHTTPServer(("127.0.0.1", int(sys.argv[2]) if len(sys.argv) > 2 else 3001), Handler).serve_forever()
