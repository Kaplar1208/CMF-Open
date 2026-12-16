"""Configuración de sys.path para importar los módulos de custom/fishing en pytest."""

from __future__ import annotations

import sys
from pathlib import Path

FISHING_DIR = Path(__file__).resolve().parent.parent
if str(FISHING_DIR) not in sys.path:
    sys.path.insert(0, str(FISHING_DIR))
