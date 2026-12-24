import json
import sqlite3
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path

import openfishing_watch as w

SCHEMA = """
create table user(id text primary key, username text, api_token text, disabled integer not null default 0);
create table lure(id text primary key, user_id text, name text, color text, type text, lost integer, favourite integer, lure_number integer);
create table tag(id text, lure_id text, name text);
create table combo(id text primary key, user_id text);
create table fish_catch(id text primary key, user_id text references user(id), caught_at integer not null,
 species text, weight_g real, length_cm real, lat real, lng real, notes text,
 catch_and_release integer not null default 0, presentation text, bite_index real,
 lure_id text references lure(id), combo_id text references combo(id), share_token text,
 created_at integer, updated_at integer);
insert into user values('u1','ana','tok',0),('u2','eva','otro',0),('u3','leo','baja',1);
insert into lure values('l1','u1','Senko','Negro','Stick Worm',0,0,1),('l2','u2','Jig',null,null,0,0,1),
 ('l3','u1','Vibrax',null,'Spinner',0,1,2),('l4','u1','Anzuelo',null,'Accesorio',0,0,3),('l5','u1','Rana',null,null,1,0,4);
insert into tag values('t1','l1','Texas'),('t2','l1','Free-Rig');
insert into combo values('c1','u1');
"""
A = "11111111-1111-4111-8111-111111111111"
B = "22222222-2222-4222-8222-222222222222"
GOOD = {"id": A, "timestamp": "2026-12-16T08:30:00-06:00", "lure": "Senko", "lure_id": "l1", "rig": "Texas",
        "lat": 10.5, "lon": -20.25, "pressure_hpa": 1013.2, "pressure_trend": "up", "wind_kmh": 12.6,
        "temp_c": 21.4, "moon_phase": "Llena 98%", "solunar_window": "major"}


class ReceiverTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        path = str(Path(self.dir.name) / "t.db")
        self.db = sqlite3.connect(path)
        self.db.executescript(SCHEMA)
        handler = type("H", (w.Handler,), {"db_path": path, "bot_key": "clave"})
        self.srv = w.ThreadingHTTPServer(("127.0.0.1", 0), handler)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()

    def tearDown(self):
        self.srv.shutdown()
        self.srv.server_close()
        self.db.close()
        self.dir.cleanup()

    def post(self, body, token="tok", path="/catches", headers=None):
        raw = body if isinstance(body, bytes) else json.dumps(body).encode()
        raw = None if body is None else raw
        req = urllib.request.Request(f"http://127.0.0.1:{self.srv.server_port}{path}", raw,
                                     headers or {"Authorization": f"Bearer {token}"})
        try:
            with urllib.request.urlopen(req, timeout=5) as r:
                return r.status, json.load(r)
        except urllib.error.HTTPError as e:
            with e:
                return e.code, json.load(e)

    def rows(self):
        return self.db.execute("select user_id, caught_at, species, lat, lng, notes, presentation, lure_id,"
                               " combo_id from fish_catch").fetchall()

    def test_saves_once(self):
        self.assertEqual(self.post([GOOD]), (200, {"saved": [A], "rejected": {}}))
        self.assertEqual(self.post([GOOD])[1]["saved"], [A])
        self.assertEqual(self.rows(), [(
            "u1", 1797431400, "Sin especificar", 10.5, -20.25,
            "Desde el reloj · 1013.2 hPa (sube) · viento 12.6 km/h · 21.4 °C · luna Llena 98% · ventana mayor",
            "Texas", "l1", "c1")])

    def test_unknown_lure_and_no_place(self):
        self.post([{"id": B, "timestamp": GOOD["timestamp"], "lure": "Jig", "lure_id": "l2", "lat": 0, "lon": 0}])
        self.assertEqual(self.rows()[0][3:8], (None, None, "Desde el reloj · Señuelo: Jig", None, None))

    def test_one_bad_catch_does_not_block_the_rest(self):
        status, r = self.post([{"id": "x"}, {"id": B, "timestamp": "ayer"}, 7, GOOD])
        self.assertEqual((status, r["saved"]), (200, [A]))
        self.assertEqual(r["rejected"][B], "fecha no válida")

    def test_bot(self):
        bot = {"Authorization": "Bot clave", "X-User": "ana"}
        self.assertEqual(self.post(None, path="/lures", headers=bot), (200, [
            {"id": "l3", "name": "Vibrax", "tags": []}, {"id": "l1", "name": "Senko Negro", "tags": ["Texas", "Free-Rig"]}]))
        self.assertEqual(self.post([{**GOOD, "source": "telegram"}], headers=bot)[1]["saved"], [A])
        self.assertEqual(self.rows()[0][0], "u1")
        self.assertTrue(self.rows()[0][5].startswith("Desde Telegram · 1013.2 hPa"))
        self.post([{"id": B, "timestamp": "2026-12-17T08:30:00-06:00", "lure": "Rana verde"}], headers=bot)
        self.assertEqual(self.post(None, headers=bot), (200, [
            {"at": 1797517800, "species": None, "rig": None, "lure": "Rana verde"},
            {"at": 1797431400, "species": None, "rig": "Texas", "lure": "Senko Negro"}]))
        self.assertEqual(self.post(None, headers={**bot, "X-User": "eva"}), (200, []))
        self.assertEqual(self.post(None, path="/lures")[0], 404)  # el token de API no basta
        for bad in ({"Authorization": "Bot otra"}, {"X-User": "leo"}, {"X-User": "nadie"}, {"X-Forwarded-For": "100.64.0.9"}):
            self.assertEqual(self.post([GOOD], headers={**bot, **bad})[0], 401)
            self.assertIn(self.post(None, path="/lures", headers={**bot, **bad})[0], (401, 404))

    def test_auth_and_bad_requests(self):
        for token in ("", "malo", "baja"):
            self.assertEqual(self.post([GOOD], token)[0], 401)
        self.assertEqual(self.post(b"{no")[0], 400)
        self.assertEqual(self.post({"a": 1})[0], 400)
        self.assertEqual(self.post([GOOD], path="/otro")[0], 404)
        self.assertEqual(self.rows(), [])


if __name__ == "__main__":
    unittest.main()
