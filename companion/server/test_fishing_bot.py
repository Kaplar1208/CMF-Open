import os
import re
import struct
import tempfile
import time
import unittest
from datetime import datetime, timezone
from pathlib import Path

import urllib.error

import face_image
import fishing_data as data
import fishing_bot as b


class FakeApi:
    def __init__(self):
        self.sent = []

    def call(self, method, fields, photo=None, timeout=30):
        self.sent.append((method, fields, photo))


def msg(text, chat=7, kind="private"):
    return {"update_id": 1, "message": {"chat": {"id": chat, "type": kind}, "text": text}}


class BotTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)
        self.api = FakeApi()
        self.bot = b.Bot(self.api, self.dir.name, lambda *a: b"PNG")

    def test_strangers_get_nothing(self):
        for text in ("/captura", "/ahora", "hola", "/salir"):
            self.bot.handle(msg(text))
        self.assertEqual(self.api.sent, [])
        self.bot.handle(msg("/start ../chats.json"))
        self.assertIn("privado", self.api.sent[0][1]["text"])
        self.assertEqual(self.bot.chats, {})

    def test_invite_works_once_and_survives_restart(self):
        code = b.invite(self.dir.name, "ana")
        self.bot.handle(msg(f"/start {code}", kind="group"))
        self.assertEqual(self.bot.chats, {})
        self.bot.handle(msg(f"/start {code}"))
        self.bot.handle(msg(f"/start {code}", chat=8))
        self.assertEqual(b.Bot(self.api, self.dir.name, None).chats, {"7": {"user": "ana"}})
        self.bot.handle(msg("/salir"))
        self.assertEqual(b.Bot(self.api, self.dir.name, None).chats, {})

    def test_old_invite(self):
        code = b.invite(self.dir.name, "ana")
        old = time.time() - 8 * 86400
        os.utime(Path(self.dir.name) / "invites" / code, (old, old))
        self.bot.handle(msg(f"/start {code}"))
        self.assertEqual(self.bot.chats, {})


OFF = -6 * 3600
DAY0 = data.local_ms("2026-12-24T00:00", OFF)
WEATHER = {"utc_offset_seconds": OFF, "hourly": {"pressure_msl": [1014]},
           "daily": {"sunrise": ["2026-12-24T07:05"], "sunset": ["2026-12-24T18:04"]},
           "current": {"pressure_msl": 1013.2, "wind_speed_10m": 12, "wind_direction_10m": 45, "temperature_2m": 21}}


class FakeStore:
    def __init__(self):
        self.up, self.saved = True, []
        self.list = [{"id": f"id{i}", "name": f"Señuelo {i}", "tags": ["Wacky", "Free-Rig"] if i == 0 else []} for i in range(11)]

    def lures(self, user):
        if not self.up:
            raise urllib.error.URLError("caído")
        return self.list

    def last(self, user):
        return [{"at": DAY0 / 1000, "species": None, "rig": "Texas", "lure": "Rana"}] if self.saved else []

    def save(self, user, catches):
        if not self.up:
            raise urllib.error.URLError("caído")
        self.saved += [(user, c) for c in catches]
        return {"saved": [c["id"] for c in catches], "rejected": {}}


class ChatCase(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)
        self.api, self.now, self.payload, self.fetches = FakeApi(), DAY0 + 20 * data.HOUR, dict(WEATHER), 0
        self.store = FakeStore()
        self.bot = self.new_bot()
        self.bot.chats = {"7": {"user": "ana"}}

    def new_bot(self):
        return b.Bot(self.api, self.dir.name, lambda *a: b"PNG", self.store, self.fetch, lambda: self.now)

    def fetch(self, lat, lon):
        self.fetches += 1
        if self.payload is None:
            raise urllib.error.URLError("sin red")
        return data.parse_weather(self.payload)

    def place(self, lat=20.123456):
        self.bot.handle({"message": {"chat": {"id": 7, "type": "private"}, "location": {"latitude": lat, "longitude": -100.987654}}})

    def texts(self):
        out = [f["text"] for m, f, _ in self.api.sent if m == "sendMessage"]
        self.api.sent.clear()
        return out

    def run_day(self, hours=24):
        """Pasa el día minuto a minuto: [(minuto, texto)]."""
        out = []
        for _ in range(int(hours * 60)):
            self.bot.tick()
            out += [(self.now, t) for t in self.texts()]
            self.now += data.MIN
        return out


class CatchTest(ChatCase):
    def press(self, text):
        """Toca el botón que empieza con `text` en el último mensaje que tenía botones."""
        markup = [f["reply_markup"] for _, f, _ in self.api.sent if "inline_keyboard" in f.get("reply_markup", {})][-1]
        data_ = next(x["callback_data"] for row in markup["inline_keyboard"] for x in row if x["text"].startswith(text))
        self.assertLessEqual(len(data_.encode()), 64)
        self.tap(data_)
        return data_

    def tap(self, data_, chat=7):
        self.bot.handle({"callback_query": {"id": "q", "data": data_, "message": {"message_id": 5, "chat": {"id": chat, "type": "private"}}}})

    def names(self):
        return [x["text"] for row in self.api.sent[-1][1]["reply_markup"]["inline_keyboard"] for x in row]

    def test_full_catch_and_repeat(self):
        self.bot.handle(msg("/captura"))
        self.press("Más")
        self.assertEqual(self.names(), ["Señuelo 8", "Señuelo 9", "Señuelo 10", "← Anteriores"])
        self.press("← Ant")
        old = self.press("Señuelo 0")
        self.assertEqual(self.names()[:3], ["Wacky", "Free Rig", "Texas"])
        self.now += 5 * data.MIN
        self.press("Free Rig")
        self.tap(old)  # doble toque: no cambia nada
        self.place(20.123456)
        (user, c), = self.store.saved
        self.assertEqual((user, c["lure_id"], c["rig"], c["lat"], c["lon"]), ("ana", "id0", "Free Rig", 20.123, -100.988))
        self.assertEqual(c["timestamp"], "2026-12-25T02:00:00+00:00")
        self.assertEqual((c["pressure_hpa"], c["source"]), (1013.2, "telegram"))
        self.assertNotIn("lat", self.bot.chats["7"])  # no cambió la zona
        self.assertTrue(self.texts()[-1].startswith("Captura guardada: Free Rig · Señuelo 0."))
        self.bot.handle(msg("/captura"))
        self.press("↻ Repetir: Free Rig · Señuelo 0")
        self.bot.handle(msg(b.BTN_NOWHERE))
        self.assertEqual(self.store.saved[1][1]["rig"], "Free Rig")
        self.assertNotIn("lat", self.store.saved[1][1])

    def test_typed_lure_without_inventory(self):
        self.store.list = []
        self.bot.handle(msg("/capturas"))
        self.assertIn("Aún no tienes", self.texts()[0])
        self.bot.handle(msg("/captura"))
        self.bot.handle(msg("  Rana   verde "))
        self.press("Texas")
        self.bot.handle(msg(b.BTN_NOWHERE))
        self.bot.handle(msg("/captura"))
        self.assertEqual(self.names(), ["↻ Repetir: Texas · Rana verde", "Rana verde"])
        self.press("Rana verde")
        self.press("Sin montaje")
        self.bot.handle(msg(b.BTN_NOWHERE))
        self.assertEqual([(c["lure"], c["lure_id"], c["rig"]) for _, c in self.store.saved],
                         [("Rana verde", None, "Texas"), ("Rana verde", None, None)])
        self.bot.handle(msg("/captura"))
        self.bot.handle(msg("rana VERDE"))
        self.assertEqual(self.bot.chats["7"]["typed"], ["rana VERDE"])
        self.texts()
        self.bot.handle(msg("/capturas"))
        self.assertEqual(self.texts(), ["Tus últimas capturas:\n• jue 24/12 00:00 – Texas · Rana"])

    def test_offline_is_kept_and_sent_once(self):
        self.place()
        self.bot.handle(msg("/captura"))
        self.press("Señuelo 3")
        self.press("Sin montaje")
        self.store.up = False
        self.bot.handle(msg(b.BTN_ZONE))
        self.assertIn("no la repitas", self.texts()[-1])
        self.bot = self.new_bot()
        self.bot.tick()
        self.store.up = True
        self.bot.tick()
        self.bot.tick()
        self.assertEqual([(c["lat"], c["rig"]) for _, c in self.store.saved], [(20.12, None)])
        self.assertEqual(len(self.texts()), 1)

    def test_strangers_expired_and_cancelled(self):
        self.bot.handle(msg("/captura"))
        key = self.bot.chats["7"]["draft"]["key"]
        self.tap(f"lure:{key}:id1", chat=9)
        self.assertEqual(self.bot.chats["7"]["draft"]["step"], "lure")
        self.tap(f"rig:{key}:Texas")  # fuera de orden
        self.assertEqual(self.bot.chats["7"]["draft"]["step"], "lure")
        self.bot.handle(msg("/cancelar"))
        self.tap(f"lure:{key}:id1")
        self.assertNotIn("draft", self.bot.chats["7"])
        self.bot.handle(msg("/captura"))
        self.press("Señuelo 1")
        self.press("Texas")
        self.now += 31 * data.MIN
        self.place()  # venció: esto es la zona
        self.assertEqual((self.store.saved, self.bot.chats["7"]["lat"]), ([], 20.12))


class NoticesTest(ChatCase):
    def test_place_is_rounded_and_required(self):
        self.bot.handle(msg("/pescar"))
        self.assertEqual(self.texts(), [b.ASK_PLACE])
        self.place()
        self.assertEqual((self.bot.chats["7"]["lat"], self.bot.chats["7"]["lon"]), (20.12, -100.99))
        self.assertNotIn("20.123", self.bot.chats_file.read_text())
        text = self.texts()[1]
        self.assertTrue(text.startswith("Buen momento: lanza a la orilla donde pega el viento.\n"), text)
        self.assertIn("busca la orilla suroeste", text)
        self.assertIn("presión 1013 hPa (baja leve), viento de 12 km/h del noreste, 21 °C", text)

    def test_whole_day(self):
        self.place()
        self.bot.handle(msg("/pescar mañana"))
        self.assertIn("mañana, vie 25/12", self.texts()[-1])
        self.now = DAY0 + 24 * data.HOUR - 30 * data.MIN
        got = self.run_day(6)
        self.bot = self.new_bot()  # reiniciar no repite avisos
        got += self.run_day(24)
        start = DAY0 + data.DAY
        self.assertEqual(got[0][0], start + b.MORNING)
        self.assertTrue(got[0][1].startswith("Hoy. Buen momento"))
        windows = [p for p in data.periods(20.12, -100.99, start, OFF)
                   if start + b.MORNING < p["start"] and p["start"] - b.BEFORE < start + data.DAY]
        self.assertGreaterEqual(len(windows), 3)
        self.assertEqual(len(got), 1 + len(windows))
        for (at, text), p in zip(got[1:], windows):
            self.assertLessEqual(p["start"] - at, b.BEFORE)
            self.assertGreater(p["start"] - at, b.BEFORE - 2 * data.MIN)
            self.assertTrue(text.startswith(f"En 30 min, ventana {p['type'].lower()} ({data.clock(p['start'], OFF)}). Buen momento"), text)
        self.assertEqual(self.bot.chats["7"]["days"], [])

    def test_no_notices_unless_asked(self):
        self.place()
        self.texts()
        self.assertEqual(self.run_day(), [])
        self.bot.handle(msg("/pescar"))
        self.bot.handle(msg("/cancelar"))
        self.texts()
        self.assertEqual(self.run_day(), [])

    def test_pressure_once_and_without_network(self):
        self.now = DAY0 + 10 * data.HOUR
        self.place()
        self.bot.handle(msg("/pescar hoy"))
        self.texts()
        self.payload = {**WEATHER, "hourly": {"pressure_msl": [1017]}}
        got = [t for _, t in self.run_day(5) if t.startswith("La presión")]
        self.assertEqual(len(got), 1)
        self.assertTrue(got[0].startswith("La presión cayó rápido. Momento difícil"), got[0])
        self.assertIn("(3.8 hPa en 3 horas)", got[0])
        self.payload, before = None, self.fetches
        got = self.run_day(9)
        self.assertLessEqual(self.fetches - before, 9 * 12 + 1)
        self.assertTrue(any("No pude consultar el clima" in t for _, t in got), got)

    def test_blocked_bot_stops(self):
        self.now = DAY0 + 6 * data.HOUR
        self.bot.chats["7"].update(lat=20.12, lon=-100.99, offset=OFF, days=["2026-12-24"])
        self.api.call = lambda *a, **k: (_ for _ in ()).throw(urllib.error.HTTPError("", 403, "", {}, None))
        self.bot.tick()
        self.assertEqual(self.bot.chats["7"]["days"], [])

    def test_reads_stage_1_file(self):
        self.bot.chats_file.write_text('{"7": "ana"}')
        self.assertEqual(self.new_bot().chats, {"7": {"user": "ana"}})


class AdviceTest(unittest.TestCase):
    def test_every_combination_reads_well(self):
        seen = set()
        for delta in (-3, -1, 0, 1, 3):
            for wind in (0, 8, 12, 25, 27, 35):
                for temp in (5, 16, 21, 33):
                    for hour in (0, 7, 12, 18):
                        w = data.parse_weather({**WEATHER, "hourly": {"pressure_msl": [1013 - delta]}, "current": {
                            "pressure_msl": 1013, "wind_speed_10m": wind, "wind_direction_10m": 315, "temperature_2m": temp}})
                        now = DAY0 + hour * data.HOUR
                        t = data.tactics(w, now)
                        head, text = b.advice.headline(w, now), b.advice.details(w, now)
                        seen.add((t["activity"], t["tactic"]))
                        self.assertLessEqual(len(head), 60)
                        self.assertLess(len(text), 600)
                        self.assertIn("del noroeste", text)
                        self.assertEqual("lancha" in text, wind > 28)
                        if delta in (-3, 3):
                            self.assertIn("rápido (3 hPa", text)
                        if t["tactic"] == "ORILLA VIENTO":
                            self.assertIn("orilla sureste", text)
                            self.assertEqual("muy despacio" in text, t["activity"] == "LENTA")
        self.assertGreaterEqual(len(seen), 10)
        self.assertLess(len(b.advice.GUIDE), 4096)


SAMPLE = {"weather": data.parse_weather(WEATHER), "tactics": data.tactics(data.parse_weather(WEATHER), DAY0),
          "solunar": {"state": "soon", "label": "MAYOR 14:20"}, "today": 0, "lure": "Texas · Senko"}


class FaceTest(unittest.TestCase):
    def size(self, png):
        self.assertEqual(png[:8], b"\x89PNG\r\n\x1a\n")
        return struct.unpack(">II", png[16:24])

    def test_renders_with_and_without_data(self):
        self.assertEqual(self.size(face_image.render(SAMPLE, "HOY", "jue 24/12")), (932, 932))
        self.assertEqual(self.size(face_image.render({}, "x" * 200)), (932, 932))

    def test_moon(self):
        full = face_image.moon(datetime(2026, 12, 24, 1, 28, tzinfo=timezone.utc))
        self.assertGreaterEqual(full[1], 98)


if __name__ == "__main__":
    unittest.main()
