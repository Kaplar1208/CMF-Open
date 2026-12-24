#!/usr/bin/env python3
"""Bot de Telegram que manda los avisos de pesca. Etapa 1: avisos de prueba, solo a invitados.

  fishing_bot.py run     <archivo-token> <carpeta-estado>            atiende el chat (no abre puertos)
  fishing_bot.py whoami  <archivo-token>                             comprueba el token y da el nombre del bot
  fishing_bot.py invite  <carpeta-estado> <usuario de OpenFishing>   crea un código de un solo uso (7 días)

El bot solo contesta en chats privados que entraron con un código (t.me/<bot>?start=<código>).
El token nunca va al registro.
"""
import json
import os
import re
import secrets
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

INVITE_DAYS = 7
CODE = re.compile(r"[A-Za-z0-9_-]{20,64}")

# Datos inventados: la etapa 1 solo prueba cómo llega el aviso.
SAMPLE = {
    "weather": {"pressure_hpa": 1013, "pressure_trend": "down", "trend_label": "Bajando", "wind_kmh": 12,
                "wind_cardinal": "NE", "temp_c": 21, "sunrise": "07:05", "sunset": "18:04"},
    "tactics": {"activity": "ACTIVA", "tactic": "ORILLA VIENTO", "color": "#4ade80"},
    "solunar": {"state": "soon", "label": "MAYOR 14:20"},
    "today": 0,
    "lure": "Texas · Senko",
}
SHORT = "PRUEBA · MAYOR 14:20 · 1013 hPa bajando · viento 12 NE · ACTIVA: orilla viento"
HELP = "Comandos:\n/prueba – manda los avisos de prueba\n/salir – dejar de recibir avisos"


def long_text():
    """Texto con marcas para saber cuántos caracteres muestra el reloj."""
    out = "PRUEBA de largo."
    while len(out) < 400:
        out += f" {len(out) + 4:03d} abcdefghijklmno"
    return out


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


class Bot:
    def __init__(self, api, folder, render):
        self.api, self.render = api, render
        self.folder = Path(folder)
        self.invites = self.folder / "invites"
        self.chats_file = self.folder / "chats.json"
        try:
            self.chats = json.loads(self.chats_file.read_text("utf-8"))
        except FileNotFoundError:
            self.chats = {}  # id del chat → usuario de OpenFishing

    def save(self):
        tmp = self.chats_file.with_suffix(".tmp")
        tmp.write_text(json.dumps(self.chats), "utf-8")
        os.replace(tmp, self.chats_file)

    def say(self, chat, text):
        self.api.call("sendMessage", {"chat_id": chat, "text": text})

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
        msg = update.get("message") or {}
        chat, text = msg.get("chat") or {}, msg.get("text") or ""
        if chat.get("type") != "private" or not text:
            return
        cid = chat["id"]
        command, _, arg = text.partition(" ")
        if command == "/start" and arg:
            user = self.use_invite(arg.strip())
            if user:
                self.chats[str(cid)] = user
                self.save()
                print("chat autorizado", flush=True)
                self.say(cid, f"Listo, quedaste conectado como {user}.\n\n{HELP}")
                return
        if str(cid) not in self.chats:
            if command == "/start":
                self.say(cid, "Este bot es privado. Pide un enlace de invitación; cada enlace sirve una sola vez.")
            return
        if command == "/prueba":
            self.test(cid)
        elif command == "/salir":
            del self.chats[str(cid)]
            self.save()
            self.say(cid, "Ya no recibirás avisos. Para volver necesitas otra invitación.")
        else:
            self.say(cid, HELP)

    def test(self, cid):
        self.say(cid, SHORT)
        self.api.call("sendPhoto", {"chat_id": cid, "caption": SHORT}, photo=self.render(SAMPLE, "PRUEBA", "Datos de ejemplo"))
        self.say(cid, long_text())
        print("prueba enviada", flush=True)

    def run(self):
        offset, wait = 0, 1
        while True:
            try:
                updates = self.api.call("getUpdates", {"offset": offset, "timeout": 50, "allowed_updates": ["message"]}, timeout=70)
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
    elif args[:1] == ["run"] and len(args) == 3:
        import face_image
        Bot(Telegram(Path(args[1]).read_text().strip()), args[2], face_image.render).run()
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main(sys.argv[1:])
