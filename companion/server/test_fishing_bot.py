import os
import re
import struct
import tempfile
import time
import unittest
from datetime import datetime, timezone
from pathlib import Path

import face_image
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
        for text in ("/prueba", "hola", "/salir"):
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
        self.assertEqual(b.Bot(self.api, self.dir.name, None).chats, {"7": "ana"})
        self.bot.handle(msg("/salir"))
        self.assertEqual(b.Bot(self.api, self.dir.name, None).chats, {})

    def test_old_invite(self):
        code = b.invite(self.dir.name, "ana")
        old = time.time() - 8 * 86400
        os.utime(Path(self.dir.name) / "invites" / code, (old, old))
        self.bot.handle(msg(f"/start {code}"))
        self.assertEqual(self.bot.chats, {})

    def test_sends_text_photo_and_long_text(self):
        self.bot.chats = {"7": "ana"}
        self.bot.handle(msg("/prueba"))
        self.assertEqual([m for m, *_ in self.api.sent], ["sendMessage", "sendPhoto", "sendMessage"])
        self.assertEqual(self.api.sent[1][2], b"PNG")
        text = self.api.sent[2][1]["text"]
        for mark in re.finditer(r"\d{3}", text):
            self.assertEqual(int(mark.group()), mark.end())


class FaceTest(unittest.TestCase):
    def size(self, png):
        self.assertEqual(png[:8], b"\x89PNG\r\n\x1a\n")
        return struct.unpack(">II", png[16:24])

    def test_renders_with_and_without_data(self):
        self.assertEqual(self.size(face_image.render(b.SAMPLE, "PRUEBA", "Datos de ejemplo")), (932, 932))
        self.assertEqual(self.size(face_image.render({}, "x" * 200)), (932, 932))

    def test_moon(self):
        full = face_image.moon(datetime(2026, 12, 24, 1, 28, tzinfo=timezone.utc))
        self.assertGreaterEqual(full[1], 98)


if __name__ == "__main__":
    unittest.main()
