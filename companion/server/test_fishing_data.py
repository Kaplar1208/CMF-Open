import json
import os
import random
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

import fishing_data as f

APP = Path(__file__).parent.parent / "apps" / "fishing.js"
JS = """
import { readFileSync } from 'node:fs'
import * as app from './fishing.mjs'
const out = JSON.parse(readFileSync(0, 'utf8')).map(({ now, lat, lon, payload }) => {
  const w = app.parseOpenMeteo(payload, now)
  const sol = app.solunar(lat, lon, now)
  const { state, label } = app.solunarStatus(sol, now, payload.utc_offset_seconds)
  const { trend_label, ...tactics } = app.tactics(w, now)
  return { w, tactics, status: { state, label }, moon: app.moonPhase(now),
    periods: sol.periods.map(({ type, start, end }) => ({ type, start, end })) }
})
process.stdout.write(JSON.stringify(out))
"""


@unittest.skipUnless(shutil.which("node") and APP.exists(), "necesita node y la app")
class SameAsTheWatchTest(unittest.TestCase):
    def test_same_results(self):
        rnd, offset, cases = random.Random(7), -6 * 3600, []
        for _ in range(400):
            now = rnd.randrange(1_767_225_600_000, 1_830_000_000_000)
            day = f.datetime.fromtimestamp(f.day_start(now, offset) / 1000 + offset, f.timezone.utc).strftime("%Y-%m-%d")
            p = round(rnd.uniform(995, 1035), 1)
            daily = {"sunrise": [f"{day}T06:{rnd.randrange(10, 60)}"], "sunset": [f"{day}T18:{rnd.randrange(10, 60)}"]}
            cases.append({"now": now, "lat": round(rnd.uniform(-55, 55), 2), "lon": round(rnd.uniform(-179, 179), 2), "payload": {
                "utc_offset_seconds": offset, "daily": daily if rnd.random() > 0.1 else {},
                "hourly": {"pressure_msl": [None, round(p + rnd.uniform(-4, 4), 1)]},
                "current": {"pressure_msl": p, "wind_speed_10m": round(rnd.uniform(0, 35), 1),
                            "wind_direction_10m": rnd.randrange(0, 361), "temperature_2m": round(rnd.uniform(-5, 38), 1)}}})
        with tempfile.TemporaryDirectory() as d:
            shutil.copy(APP, Path(d) / "fishing.mjs")
            (Path(d) / "run.mjs").write_text(JS, "utf-8")
            r = subprocess.run(["node", "run.mjs"], cwd=d, input=json.dumps(cases).encode(), capture_output=True,
                               timeout=60, env={**os.environ, "TZ": "Etc/GMT+6"})
        self.assertEqual(r.returncode, 0, r.stderr.decode()[-500:])
        for c, js in zip(cases, json.loads(r.stdout), strict=True):
            w = f.parse_weather(c["payload"])
            ps = f.periods(c["lat"], c["lon"], c["now"], offset)
            self.assertEqual(w, {k: js["w"][k] for k in w})
            self.assertEqual(f.tactics(w, c["now"]), js["tactics"])
            self.assertEqual(ps, js["periods"])
            self.assertEqual(f.solunar_status(ps, c["now"], offset), js["status"])
            self.assertEqual(list(f.moon_phase(c["now"])), js["moon"])


if __name__ == "__main__":
    unittest.main()
