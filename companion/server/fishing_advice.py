"""Pone en palabras lo que calcula fishing_data: qué hacer, por qué y cómo, sin saber leer los datos.

La primera línea de cada aviso basta por sí sola: es lo que seguro se alcanza a ver en un reloj.
"""
from fishing_data import CARDINALS, clock, jround, tactics

WINDS = ("norte", "noreste", "este", "sureste", "sur", "suroeste", "oeste", "noroeste")
MOMENT = {"ACTIVA": "Buen momento", "MODERADA": "Momento regular", "LENTA": "Momento difícil"}
SHORT = {
    "ORILLA VIENTO": "lanza a la orilla donde pega el viento",
    "FONDO / LENTO": "pesca al fondo y despacio",
    "SUPERFICIE / MEDIA": "empieza en la superficie",
    "MEDIA AGUA": "pesca a media agua",
}

GUIDE = """Cómo leer la imagen

PRESIÓN: importa más si cambia que el número.
• Baja leve: suelen comer más.
• Estable: normal.
• Sube leve: normal.
• Sube fuerte o caída brusca: suelen quedarse quietos; pesca lento.

VIENTO: de dónde viene. Empuja la comida a la orilla contraria.

VENTANA: horas en que, según la tabla solunar, suelen comer más. La MAYOR dura 2 horas y la MENOR 1 hora.

COLOR DE LA TÁCTICA
• Verde, ACTIVA: buen momento.
• Amarillo, MODERADA: regular.
• Rojo, LENTA: difícil, ve despacio.

TÁCTICA
• Orilla viento: lanza a la orilla donde pega el viento.
• Fondo / lento: arrastra el señuelo por el fondo, con pausas.
• Superficie / media: empieza arriba y baja poco a poco.
• Media agua: ni en el fondo ni en la superficie.

Abajo: la luna y las horas en que sale ↑ y se pone ↓ el sol.

Son guías, no garantías: si algo te funciona, síguelo."""


def _why(w, t):
    trend, wind, temp, window = w["trend"], w["wind_kmh"], w["temp_c"], t["window"]
    delta = f"{abs(w['delta_3h']):g} hPa en 3 horas"
    if t["activity"] == "ACTIVA":
        if trend == "down_mild":
            return "la presión baja poco a poco y eso suele ponerlos a comer."
        text = "hay poca luz y algo de viento, y a esa hora suelen comer más."
        if trend in ("up_fast", "down_fast"):
            return f"{text} Pero la presión {'subió' if trend == 'up_fast' else 'cayó'} rápido ({delta}): si no pican, ve más lento."
        return text + (" Como está fresco, empieza por el fondo." if t["tactic"] == "FONDO / LENTO" else "")
    if trend == "up_fast":
        return f"la presión subió rápido ({delta}) y suelen quedarse quietos, pegados al fondo."
    if trend == "down_fast":
        return f"la presión cayó rápido ({delta}) y suelen dejar de comer. Puede venir mal tiempo."
    if wind > 28:
        return "hay demasiado viento y cuesta sentir la picada."
    if temp < 14 and window == "day":
        return "hace frío y se mueven poco."
    if t["tactic"] == "FONDO / LENTO":
        return "está fresco y se mueven menos." if temp < 18 else "hace calor y suelen buscar agua más profunda."
    return "no hay cambios fuertes en el clima."


def _how(w, t):
    slow = t["activity"] == "LENTA"
    if t["tactic"] == "ORILLA VIENTO":
        i = CARDINALS.index(w["wind_cardinal"])
        text = f"busca la orilla {WINDS[(i + 4) % 8]}, donde el viento junta la comida. "
        return text + ("Recoge muy despacio, cerca del fondo." if slow else "Usa algo que se mueva, como spinner o cuchara.")
    if t["tactic"] == "FONDO / LENTO":
        return "deja que el señuelo toque fondo, arrástralo poco a poco y haz pausas de 5 a 10 segundos. Van bien Texas y Dropshot."
    if t["tactic"] == "SUPERFICIE / MEDIA":
        return "lanza cerca de la orilla y de las plantas, y recoge arriba. Si no pican, baja un poco. Va bien Wacky sin peso."
    return "deja caer el señuelo a la mitad y muévelo con tirones suaves. Si en 20 minutos no pican, cambia de profundidad. Va bien Wacky."


def headline(w, now):
    t = tactics(w, now)
    return f"{MOMENT[t['activity']]}: {SHORT[t['tactic']]}."


def details(w, now):
    t = tactics(w, now)
    care = "\nCuidado: viento fuerte, mejor no salgas en lancha." if w["wind_kmh"] > 28 else ""
    return (f"Por qué: {_why(w, t)}\n\nQué hacer: {_how(w, t)}{care}\n\n"
            f"Datos: presión {jround(w['pressure_hpa'])} hPa ({w['trend_label'].lower()}), viento de {jround(w['wind_kmh'])} km/h "
            f"del {WINDS[CARDINALS.index(w['wind_cardinal'])]}, {jround(w['temp_c'])} °C.")


def window(p, offset):
    return f"{p['type'].lower()}, de {clock(p['start'], offset)} a {clock(p['end'], offset)}"


def window_tip(kind):
    return f"Ventana {kind.lower()}: {'2 horas' if kind == 'MAYOR' else '1 hora'} en que suelen comer más, según la tabla solunar."
