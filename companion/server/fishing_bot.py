#!/usr/bin/env python3
"""Bot de Telegram que manda los avisos de pesca, solo a invitados.

  fishing_bot.py run     <archivo-token> <carpeta-estado> <archivo-clave>   atiende el chat (no abre puertos)
  fishing_bot.py whoami  <archivo-token>                             comprueba el token y da el nombre del bot
  fishing_bot.py invite  <carpeta-estado> <usuario de OpenFishing>   crea un código de un solo uso (7 días)

El bot solo contesta en chats privados que entraron con un código (t.me/<bot>?start=<código>).
El token y las ubicaciones nunca van al registro. La ubicación se guarda redondeada a ~1 km.

Los días activados con /pescar manda: resumen a las 5:30, aviso 30 min antes de cada ventana
solunar y aviso si la presión cambia rápido. Cada aviso es un texto (lo que muestra un reloj)
y, sin sonido, la imagen de la carátula.

/captura pide señuelo (botón o escrito), montaje y ubicación, y la guarda en el OpenFishing de esa
persona a través de openfishing_watch.py. Si no responde, queda pendiente y se reintenta. Quien no
use OpenFishing solo necesita que exista su usuario: escribe sus señuelos y ve lo suyo con /capturas.
"""
import json
import math
import os
import re
import secrets
import sys
import time
import unicodedata
import urllib.error
import urllib.request
import uuid
from datetime import datetime, timezone
from pathlib import Path

import fishing_advice as advice
import fishing_data as data
from fishing_data import HOUR, MIN

INVITE_DAYS = 7
CODE = re.compile(r"[A-Za-z0-9_-]{20,64}")

WEATHER_EVERY, WEATHER_RETRY, WEATHER_MAX = 15 * MIN, 5 * MIN, 2 * HOUR
MORNING, MORNING_END = 5.5 * HOUR, 9 * HOUR  # hora local; antes de MORNING no se avisa nada
BEFORE = 30 * MIN
PRESSURE_AGAIN = 6 * HOUR
DRAFT_MAX = 30 * MIN  # una captura a medias vence; después, una ubicación vuelve a ser la zona
PAGE = 8
TYPED_MAX = 20  # señuelos escritos a mano que se recuerdan como botones
DEFAULT_OFFSET = -6 * 3600  # hora de México, solo hasta que el chat mande su zona
ASK_LURE = "¿Con qué señuelo? Elige uno o escribe su nombre."
RIGS = ("Texas", "Wacky", "Free Rig", "Dropshot", "Jig Head", "Carolina", "Ned")  # los de apps/fishing.js
BTN_ZONE, BTN_NOWHERE = "Usar mi zona", "Sin ubicación"
WEEKDAYS = ("lun", "mar", "mié", "jue", "vie", "sáb", "dom")

COMMANDS = {
    "captura": "registrar una captura en OpenFishing",
    "capturas": "ver tus últimas capturas",
    "ahora": "cómo está la pesca en este momento",
    "pescar": "avisos por hoy (o /pescar mañana)",
    "cancelar": "apagar los avisos, o dejar una captura a medias",
    "guia": "cómo leer la imagen y los avisos",
    "salir": "desconectarte y borrar tus datos",
}
HELP = "Comandos:\n" + "\n".join(f"/{k} – {v}" for k, v in COMMANDS.items())
ASK_PLACE = ("Primero mándame el lugar donde pescas: clip 📎 → Ubicación. Puedes mover el mapa a otro sitio. "
             "Guardo solo la zona (~1 km) y con ella consulto el clima en Open-Meteo.")
NO_WEATHER = "No pude consultar el clima. Intenta otra vez en unos minutos."


class Telegram:
    def __init__(self, token):
        self._base = f"https://api.telegram.org/bot{token}/"

    def call(self, method, fields, photo=None, timeout=30):
        if photo is None:
            body, kind = json.dumps(fields).encode(), "application/json"
        else:
            mark = secrets.token_hex(16)
            parts = [f'--{mark}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n{v}\r\n'.encode()
                     for k, v in fields.items()]
            parts.append(f'--{mark}\r\nContent-Disposition: form-data; name="photo"; filename="pesca.png"\r\n'
                         "Content-Type: image/png\r\n\r\n".encode() + photo + f"\r\n--{mark}--\r\n".encode())
            body, kind = b"".join(parts), f"multipart/form-data; boundary={mark}"
        req = urllib.request.Request(self._base + method, body, {"Content-Type": kind})
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return json.load(r)["result"]


def plain(text):
    return "".join(c for c in unicodedata.normalize("NFD", text.strip().lower()) if not unicodedata.combining(c))


class OpenFishing:
    """El receptor local (openfishing_watch.py), en nombre de un usuario."""
    def __init__(self, key, base="http://127.0.0.1:3001"):
        self._key, self._base = key, base

    def _call(self, user, path, body=None):
        req = urllib.request.Request(self._base + path, None if body is None else json.dumps(body).encode(),
                                     {"Authorization": f"Bot {self._key}", "X-User": user})
        with urllib.request.urlopen(req, timeout=20) as r:
            return json.load(r)

    def lures(self, user):
        return self._call(user, "/lures")

    def last(self, user):
        return self._call(user, "/catches")

    def save(self, user, catches):
        return self._call(user, "/catches", catches)


def rigs_of(tags):
    """Montajes conocidos entre las etiquetas del señuelo ("Free-Rig", "Texas Rig"…)."""
    def key(t):
        return re.sub(r"rig$", "", re.sub(r"[^a-z]", "", t.lower()))
    have = {key(t) for t in tags}
    return [x for x in RIGS if key(x) in have]


def buttons(rows):
    return {"inline_keyboard": [[{"text": t, "callback_data": d} for t, d in row] for row in rows]}


class Bot:
    def __init__(self, api, folder, render, store=None, fetch=data.fetch_weather, now=lambda: time.time() * 1000):
        self.api, self.render, self.store, self.fetch, self.now = api, render, store, fetch, now
        self.weather = {}  # (lat, lon) → {at, tried, w}
        self.folder = Path(folder)
        self.invites = self.folder / "invites"
        self.chats_file = self.folder / "chats.json"
        try:
            # id del chat → {user, lat, lon, offset, days: [fechas], sent: [avisos de esos días], pressure,
            #               draft: captura a medias, last: último señuelo y montaje,
            #               typed: señuelos escritos a mano, pending: capturas sin guardar}
            self.chats = {k: {"user": v} if isinstance(v, str) else v
                          for k, v in json.loads(self.chats_file.read_text("utf-8")).items()}
        except FileNotFoundError:
            self.chats = {}

    def save(self):
        tmp = self.chats_file.with_suffix(".tmp")
        tmp.write_text(json.dumps(self.chats), "utf-8")
        os.replace(tmp, self.chats_file)

    def say(self, chat, text, markup=None):
        self.api.call("sendMessage", {"chat_id": chat, "text": text, **({"reply_markup": markup} if markup else {})})

    def picture(self, cid, now, title, subtitle):
        """La carátula, sin sonido. Es un extra: si falla, el texto ya llegó."""
        chat = self.chats[str(cid)]
        w = self.weather_of(chat)
        ps = data.periods(chat["lat"], chat["lon"], now, chat["offset"])
        state = {"weather": w, "tactics": data.tactics(w, now) if w else None, "moon_name": data.moon_phase(now)[1],
                 "solunar": data.solunar_status(ps, now, chat["offset"])}
        try:
            png = self.render(state, title, subtitle, datetime.fromtimestamp(now / 1000, timezone.utc))
            self.api.call("sendPhoto", {"chat_id": cid, "disable_notification": "true"}, photo=png)
        except (OSError, ValueError) as e:
            print(f"imagen no enviada: {type(e).__name__} {getattr(e, 'code', '')}", file=sys.stderr, flush=True)

    def weather_of(self, chat):
        """Clima de la zona del chat; de paso actualiza su hora local, que cambia con el horario de verano."""
        w = self.weather_at(chat["lat"], chat["lon"])
        if w and chat.get("offset") != w["utc_offset_s"]:
            chat["offset"] = w["utc_offset_s"]
            self.save()
        return w

    def weather_at(self, lat, lon):
        """Clima de un lugar (caché de 15 min); None si no hay uno de menos de 2 h."""
        place, now = (round(lat, 2), round(lon, 2)), self.now()
        self.weather = {k: v for k, v in self.weather.items() if now - v["tried"] < WEATHER_MAX}
        c = self.weather.get(place) or {"at": None, "tried": None, "w": None}
        fresh = c["at"] is not None and now - c["at"] < WEATHER_EVERY
        if not fresh and (c["tried"] is None or now - c["tried"] >= WEATHER_RETRY):
            c["tried"] = now
            self.weather[place] = c
            try:
                c["w"], c["at"] = self.fetch(*place), now
            except (OSError, ValueError, KeyError, TypeError) as e:
                print(f"clima no disponible: {type(e).__name__} {getattr(e, 'code', '')}", file=sys.stderr, flush=True)
        if c["at"] is None or now - c["at"] > WEATHER_MAX:
            return None
        return c["w"]

    def ready(self, cid):
        """El clima, si el chat ya tiene zona y hora local; si no, le dice qué falta."""
        chat = self.chats[str(cid)]
        if "lat" not in chat:
            self.say(cid, ASK_PLACE)
            return None
        w = self.weather_of(chat)
        if not w:
            self.say(cid, NO_WEATHER)
        return w

    def use_invite(self, code):
        """Usuario del código, que deja de servir; None si no existe o venció."""
        if not CODE.fullmatch(code):
            return None
        path = self.invites / code
        try:
            user, age = path.read_text("utf-8"), time.time() - path.stat().st_mtime
            path.unlink()
        except FileNotFoundError:
            return None
        return user if age < INVITE_DAYS * 86400 else None

    def handle(self, update):
        if "callback_query" in update:
            return self.button(update["callback_query"])
        msg = update.get("message") or {}
        chat, text = msg.get("chat") or {}, msg.get("text") or ""
        if chat.get("type") != "private":
            return
        cid = chat["id"]
        if msg.get("location") and str(cid) in self.chats:
            if self.draft(cid, "place"):
                return self.finish(cid, msg["location"])
            return self.set_place(cid, msg["location"])
        if not text:
            return
        command, _, arg = text.partition(" ")
        if command == "/start" and arg:
            user = self.use_invite(arg.strip())
            if user:
                self.chats[str(cid)] = {**self.chats.get(str(cid), {}), "user": user}
                self.save()
                print("chat autorizado", flush=True)
                self.say(cid, f"Listo, quedaste conectado como {user}.\n\n{ASK_PLACE}\n\n{HELP}")
                return
        if str(cid) not in self.chats:
            if command == "/start":
                self.say(cid, "Este bot es privado. Pide un enlace de invitación; cada enlace sirve una sola vez.")
            return
        if self.draft(cid, "place") and text in (BTN_ZONE, BTN_NOWHERE):
            self.finish(cid, None, zone=text == BTN_ZONE)
        elif command == "/captura":
            self.start_catch(cid, msg.get("date"))
        elif command == "/capturas":
            self.show_catches(cid)
        elif self.draft(cid, "lure") and not text.startswith("/"):
            self.typed_lure(cid, text)
        elif command == "/cancelar" and self.draft(cid):
            self.chats[str(cid)].pop("draft")
            self.save()
            self.say(cid, "Captura descartada. Tus avisos siguen igual.", {"remove_keyboard": True})
        elif command == "/ahora":
            self.show_now(cid)
        elif command == "/pescar":
            self.go_fishing(cid, plain(arg))
        elif command == "/cancelar":
            self.chats[str(cid)].update(days=[], sent=[])
            self.save()
            self.say(cid, "Avisos apagados. Para encenderlos otra vez: /pescar")
        elif command in ("/guia", "/guía"):
            self.say(cid, advice.GUIDE)
        elif command == "/salir":
            del self.chats[str(cid)]
            self.save()
            self.say(cid, "Listo, borré tu zona y ya no recibirás avisos. Para volver necesitas otra invitación.")
        else:
            self.say(cid, HELP)

    # ---- capturas ----
    def draft(self, cid, step=None):
        """La captura a medias del chat, si no venció y va en `step`."""
        d = self.chats[str(cid)].get("draft")
        return d if d and self.now() - d["opened"] < DRAFT_MAX and step in (None, d["step"]) else None

    def start_catch(self, cid, date=None):
        lures = self.lures(cid)
        if lures is None:
            return
        chat, now = self.chats[str(cid)], self.now()
        # `key` va en cada botón: los de una captura anterior ya no hacen nada.
        chat["draft"] = {"key": secrets.token_hex(3), "opened": now, "at": date * 1000 if date else now, "step": "lure"}
        self.save()
        self.say(cid, ASK_LURE, self.lure_buttons(chat, lures, 0))

    def lures(self, cid):
        """Señuelos de esa persona, primero los escritos a mano; None (y se lo dice) si OpenFishing no responde."""
        chat = self.chats[str(cid)]
        try:
            return [{"id": f"#{i}", "name": n, "tags": []} for i, n in enumerate(chat.get("typed", []))] + self.store.lures(chat["user"])
        except (OSError, ValueError) as e:
            print(f"señuelos no disponibles: {type(e).__name__} {getattr(e, 'code', '')}", file=sys.stderr, flush=True)
            self.say(cid, "OpenFishing no responde. Intenta otra vez en unos minutos.")
            return None

    def typed_lure(self, cid, text):
        chat, name = self.chats[str(cid)], " ".join(text.split())[:60]
        if not name:
            return
        same = [n for n in chat.get("typed", []) if plain(n) == plain(name)]
        chat["typed"] = [name, *(n for n in chat.get("typed", []) if n not in same)][:TYPED_MAX]
        self.say(cid, *self.ask_rig(chat, {"id": None, "name": name, "tags": []}))

    def ask_rig(self, chat, lure):
        """Anota el señuelo en la captura y da (texto, botones) para elegir el montaje."""
        d = chat["draft"]
        d.update(lure=lure["name"], lure_id=lure["id"], step="rig")
        self.save()
        own = rigs_of(lure["tags"])
        names = own + [x for x in RIGS if x not in own]
        rows = [[(x, f"rig:{d['key']}:{x}") for x in names[i:i + 2]] for i in range(0, len(names), 2)]
        return f"{lure['name']}\n\n¿Con qué montaje?", buttons([*rows, [("Sin montaje", f"rig:{d['key']}:")]])

    def show_catches(self, cid):
        chat = self.chats[str(cid)]
        try:
            rows = self.store.last(chat["user"])
        except (OSError, ValueError) as e:
            print(f"capturas no disponibles: {type(e).__name__} {getattr(e, 'code', '')}", file=sys.stderr, flush=True)
            return self.say(cid, "OpenFishing no responde. Intenta otra vez en unos minutos.")
        off = chat.get("offset", DEFAULT_OFFSET)
        lines = [f"• {self.date(r['at'] * 1000, off)} {data.clock(r['at'] * 1000, off)} – "
                 + " · ".join(filter(None, (r["species"], r["rig"], r["lure"]))) for r in rows]
        self.say(cid, "Tus últimas capturas:\n" + "\n".join(lines) if lines else "Aún no tienes capturas. Registra una con /captura")

    def lure_buttons(self, chat, lures, page):
        key, last, rows = chat["draft"]["key"], chat.get("last"), []
        if page == 0 and last and (last["lure_id"] is None or any(x["id"] == last["lure_id"] for x in lures)):
            rows.append([(f"↻ Repetir: {self.label(last)}"[:60], f"again:{key}")])
        rows += [[(x["name"][:60], f"lure:{key}:{x['id']}")] for x in lures[page * PAGE:(page + 1) * PAGE]]
        turn = [("← Anteriores", f"page:{key}:{page - 1}")] if page else []
        if len(lures) > (page + 1) * PAGE:
            turn.append(("Más →", f"page:{key}:{page + 1}"))
        return buttons(rows + ([turn] if turn else []))

    @staticmethod
    def label(c):
        return " · ".join(filter(None, (c.get("rig"), c["lure"])))

    def button(self, q):
        msg = q.get("message") or {}
        cid = (msg.get("chat") or {}).get("id")
        if (msg.get("chat") or {}).get("type") != "private" or str(cid) not in self.chats:
            return
        kind, key, arg = ((q.get("data") or "").split(":", 2) + ["", ""])[:3]
        d = self.draft(cid)
        ok = d and d["key"] == key and d["step"] == {"rig": "rig"}.get(kind, "lure")
        self.api.call("answerCallbackQuery", {"callback_query_id": q["id"], **({} if ok else {"text": "Ese botón ya no sirve. Usa /captura"})})
        if not ok:
            return
        chat = self.chats[str(cid)]

        def edit(text, markup=None):
            self.api.call("editMessageText", {"chat_id": cid, "message_id": msg["message_id"], "text": text,
                                              **({"reply_markup": markup} if markup else {})})

        if kind == "rig":
            d["rig"] = arg if arg in RIGS else None
        elif kind == "again" and chat.get("last"):
            d.update(chat["last"])
        elif kind in ("lure", "page"):
            lures = self.lures(cid)
            if lures is None:
                return
            if kind == "page":
                return edit(ASK_LURE, self.lure_buttons(chat, lures, max(0, int(arg)) if arg.isdigit() else 0))
            lure = next((x for x in lures if x["id"] == arg), None)
            if not lure:
                return self.say(cid, "Ese señuelo ya no está en tu lista. Elige otro.")
            return edit(*self.ask_rig(chat, {**lure, "id": None} if arg.startswith("#") else lure))
        else:
            return
        d["step"] = "place"
        self.save()
        zone = [[{"text": BTN_ZONE}]] if "lat" in chat else []
        try:
            edit(self.label(d))
        except OSError:
            pass  # solo quita los botones
        self.say(cid, "¿Dónde fue?", {"resize_keyboard": True, "one_time_keyboard": True, "keyboard": [
            [{"text": "📍 Enviar mi ubicación", "request_location": True}], *zone, [{"text": BTN_NOWHERE}]]})

    def finish(self, cid, loc, zone=False):
        """Arma la captura, la deja pendiente en disco y trata de guardarla ya."""
        chat, d = self.chats[str(cid)], self.chats[str(cid)]["draft"]
        c = {"id": str(uuid.uuid4()), "source": "telegram", "lure": d["lure"], "lure_id": d["lure_id"], "rig": d.get("rig"),
             "timestamp": datetime.fromtimestamp(d["at"] / 1000, timezone.utc).isoformat(timespec="seconds")}
        if loc:
            c.update(lat=round(float(loc["latitude"]), 3), lon=round(float(loc["longitude"]), 3))  # ~100 m, como el reloj
        elif zone and "lat" in chat:
            c.update(lat=chat["lat"], lon=chat["lon"])
        near = (c["lat"], c["lon"]) if "lat" in c else (chat["lat"], chat["lon"]) if "lat" in chat else None
        pct, moon = data.moon_phase(d["at"])
        c["moon_phase"] = f"{moon} {pct}%"
        w = self.weather_at(*near) if near else None
        if w:
            c.update({k: w[k] for k in ("pressure_hpa", "pressure_trend", "wind_kmh", "temp_c")})
        if near:
            off = w["utc_offset_s"] if w else chat.get("offset") or 0
            state = data.solunar_status(data.periods(*near, d["at"], off), d["at"], off)["state"]
            c["solunar_window"] = state if state in ("major", "minor") else "none"
        chat["last"] = {k: d.get(k) for k in ("lure", "lure_id", "rig")}
        chat.setdefault("pending", []).append(c)
        del chat["draft"]
        self.save()
        done = self.flush(str(cid))
        extra = "" if w else "\nSin datos del clima."
        self.say(cid, (f"Captura guardada: {self.label(c)}.{extra}\n\nPara verla: /capturas. En OpenFishing puedes agregar especie, peso y foto."
                       if done else f"OpenFishing no responde. Guardé la captura ({self.label(c)}) y la subo en cuanto vuelva; no la repitas."),
                 {"remove_keyboard": True})

    def flush(self, cid):
        """Guarda en OpenFishing las capturas pendientes; True si ya no queda ninguna."""
        chat = self.chats[cid]
        todo = chat.get("pending")
        if not todo:
            return True
        try:
            r = self.store.save(chat["user"], todo[:50])
        except (OSError, ValueError) as e:
            print(f"capturas pendientes: {type(e).__name__} {getattr(e, 'code', '')}", file=sys.stderr, flush=True)
            return False
        gone = set(r["saved"]) | set(r["rejected"])
        chat["pending"] = [c for c in todo if c["id"] not in gone]
        self.save()
        print(f"capturas guardadas: {len(r['saved'])}, rechazadas: {len(r['rejected'])}", flush=True)
        return not chat["pending"] and not r["rejected"]

    # ---- zona y avisos ----
    def set_place(self, cid, loc):
        chat = self.chats[str(cid)]
        chat.update(lat=round(float(loc["latitude"]), 2), lon=round(float(loc["longitude"]), 2), sent=chat.get("sent", []))
        chat.pop("offset", None)
        chat.pop("pressure", None)
        self.save()
        self.say(cid, "Zona guardada. Para cambiarla, manda otra ubicación. Para recibir avisos hoy: /pescar")
        self.show_now(cid)

    def show_now(self, cid):
        w = self.ready(cid)
        if not w:
            return
        now, off = self.now(), w["utc_offset_s"]
        ps = data.periods(self.chats[str(cid)]["lat"], self.chats[str(cid)]["lon"], now, off)
        inside = [p for p in ps if p["start"] <= now < p["end"]]
        nxt = next((p for p in ps if p["start"] > now), None)
        lines = [f"Estás en ventana {advice.window(p, off)}: aprovecha, suelen comer más." for p in inside]
        if nxt:
            lines.append(f"Próxima ventana: {advice.window(nxt, off)}.")
        self.say(cid, "\n\n".join([advice.headline(w, now), *lines, advice.details(w, now)]))
        self.picture(cid, now, data.clock(now, off), self.date(now, off))

    @staticmethod
    def date(ms, offset):
        d = datetime.fromtimestamp(ms / 1000 + offset, timezone.utc)
        return f"{WEEKDAYS[d.weekday()]} {d.day}/{d.month}"

    @staticmethod
    def day(ms, offset):
        return datetime.fromtimestamp(ms / 1000 + offset, timezone.utc).strftime("%Y-%m-%d")

    def day_text(self, chat, at, now):
        """Ventanas del día local de `at` que aún no terminan."""
        off, start = chat["offset"], data.day_start(at, chat["offset"])
        ps = [p for p in data.periods(chat["lat"], chat["lon"], now, off)
              if start <= p["start"] < start + data.DAY and p["end"] > now]
        return "\n".join(f"• {advice.window(p, off).capitalize()}" for p in ps) or "Ya no quedan ventanas."

    def go_fishing(self, cid, when):
        if when not in ("", "hoy", "manana"):
            return self.say(cid, "Usa /pescar para hoy o /pescar mañana")
        w = self.ready(cid)
        if not w:
            return
        chat, now, off = self.chats[str(cid)], self.now(), w["utc_offset_s"]
        at = now + (data.DAY if when == "manana" else 0)
        day, today = self.day(at, off), self.day(now, off)
        chat["days"] = sorted({d for d in chat.get("days", []) if d >= today} | {day})
        chat["sent"] = [s for s in chat.get("sent", []) if s[0] >= today]
        if at == now and now - data.day_start(now, off) >= MORNING:
            chat["sent"].append([today, "resumen", 0])  # esta respuesta ya es el resumen
        self.save()
        self.say(cid, f"Avisos encendidos para {'mañana' if when == 'manana' else 'hoy'}, {self.date(at, off)}.\n\n"
                      f"Mejores horas para pescar:\n{self.day_text(chat, at, now)}\n\n"
                      "Te aviso 30 minutos antes de cada una. Para apagarlos: /cancelar")

    def tick(self):
        """Manda los avisos que tocan en este momento."""
        for cid in list(self.chats):
            chat = self.chats[cid]
            if chat.get("pending") and self.flush(cid):
                try:
                    self.say(cid, "Listo, ya se guardaron en OpenFishing las capturas que estaban pendientes.")
                except OSError:
                    pass
            if not chat.get("days") or chat.get("offset") is None:
                continue
            try:
                self.notices(cid, chat, self.now())
            except urllib.error.HTTPError as e:
                if e.code == 403:  # bloqueó al bot: no insistir
                    chat["days"] = []
                    self.save()
                print(f"aviso no enviado: {e.code}", file=sys.stderr, flush=True)
            except Exception as e:
                print(f"aviso no enviado: {type(e).__name__}", file=sys.stderr, flush=True)

    def notices(self, cid, chat, now):
        off = chat["offset"]
        today, local = self.day(now, off), now - data.day_start(now, off)
        if today not in chat["days"]:
            if chat["days"][-1] < today:
                chat.update(days=[], sent=[])
                self.save()
            return
        if local < MORNING:
            return
        w = self.weather_of(chat)
        lead = advice.headline(w, now) if w else "No pude consultar el clima."
        more = f"\n\n{advice.details(w, now)}" if w else ""
        sent = chat.setdefault("sent", [])

        def send(kind, key, text, title, subtitle):
            self.say(cid, text)
            sent.append([today, kind, key])
            self.save()
            print(f"aviso enviado: {kind}", flush=True)
            self.picture(cid, now, title, subtitle)

        if local < MORNING_END and not any(s[:2] == [today, "resumen"] for s in sent):
            send("resumen", 0, f"Hoy. {lead}\n\nMejores horas:\n{self.day_text(chat, now, now)}{more}", "HOY", self.date(now, off))
        for p in data.periods(chat["lat"], chat["lon"], now, off):
            # Misma ventana aunque cambie la zona y se mueva unos minutos.
            known = any(s[1] == p["type"] and abs(s[2] - p["start"]) < 45 * MIN for s in sent)
            if p["start"] - BEFORE <= now < p["start"] and not known:
                minutes = math.ceil((p["start"] - now) / MIN)
                at = data.clock(p["start"], off)
                send(p["type"], p["start"], f"En {minutes} min, ventana {p['type'].lower()} ({at}). {lead}\n\n{advice.window_tip(p['type'])}{more}", f"{p['type']} {at}", f"en {minutes} min")
        if w and w["trend"] in ("down_fast", "up_fast"):
            last = chat.get("pressure")
            if not last or last[0] != w["trend"] or now - last[1] >= PRESSURE_AGAIN:
                chat["pressure"] = [w["trend"], now]
                send("presion", now, f"La presión {'subió' if w['trend'] == 'up_fast' else 'cayó'} rápido. {lead}{more}", "PRESIÓN", w["trend_label"])

    def run(self):
        offset, wait = 0, 1
        try:
            self.api.call("setMyCommands", {"commands": [{"command": k, "description": v} for k, v in COMMANDS.items()]})
        except (OSError, ValueError):
            pass  # solo es el menú
        while True:
            self.tick()
            try:
                updates = self.api.call("getUpdates", {"offset": offset, "timeout": 50, "allowed_updates": ["message", "callback_query"]}, timeout=70)
                wait = 1
            except (OSError, ValueError) as e:
                if isinstance(e, urllib.error.HTTPError) and e.code in (401, 404):
                    sys.exit("Telegram rechazó el token")
                print(f"sin conexión con Telegram: {type(e).__name__} {getattr(e, 'code', '')}", file=sys.stderr, flush=True)
                time.sleep(wait)
                wait = min(wait * 2, 60)
                continue
            for u in updates:
                offset = u["update_id"] + 1
                try:
                    self.handle(u)
                except Exception as e:  # un mensaje malo no detiene al bot
                    print(f"mensaje no atendido: {type(e).__name__} {getattr(e, 'code', '')}", file=sys.stderr, flush=True)


def invite(folder, user):
    path = Path(folder) / "invites"
    path.mkdir(mode=0o700, exist_ok=True)
    code = secrets.token_urlsafe(18)
    (path / code).write_text(user, "utf-8")
    return code


def main(args):
    if args[:1] == ["invite"] and len(args) == 3:
        print(invite(args[1], args[2]))
    elif args[:1] == ["whoami"] and len(args) == 2:
        try:
            print(Telegram(Path(args[1]).read_text().strip()).call("getMe", {})["username"])
        except urllib.error.HTTPError as e:
            sys.exit(f"Telegram no aceptó el token ({e.code})")
    elif args[:1] == ["run"] and len(args) == 4:
        import face_image
        Bot(Telegram(Path(args[1]).read_text().strip()), args[2], face_image.render,
            OpenFishing(Path(args[3]).read_text().strip())).run()
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main(sys.argv[1:])
