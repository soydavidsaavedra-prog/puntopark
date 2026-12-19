#!/usr/bin/env python3
"""Aplica la configuración de un cliente (cliente/cliente.json + logos) a todo el sistema.

    python3 tools/cliente/aplicar.py              # genera los archivos
    python3 tools/cliente/aplicar.py --verificar  # falla si algo generado no está al día

Requiere Python 3.9+ y Pillow (pip install pillow). Se corre desde cualquier carpeta.

Lee:
  cliente/cliente.json     nombre, colores, applicationId, Supabase, dueño, tarifas, medios de pago
  cliente/logo.png         logo completo (pantalla de acceso de la app y del panel)
  cliente/isologo.png      símbolo cuadrado (ícono de la app, cabecera del panel, pestaña)

Genera (no editar a mano: se sobrescriben):
  domain/src/main/kotlin/com/estacionamiento/domain/cliente/Cliente.kt
  app/src/main/res/drawable-nodpi/{logo,isologo}_marca.png
  app/src/main/res/mipmap-*/ic_launcher_foreground.png
  app/src/main/res/values/cliente.xml
  web/lib/marca.ts, web/app/marca.css, web/public/{logo,isologo}.png
  supabase/cliente/1a_esquema.sql, 1b_esquema.sql, 1c_esquema.sql   (migraciones en 3 partes)
  supabase/cliente/2_dueno_y_configuracion.sql

El applicationId, la versión y el servidor (Supabase) los lee Gradle directo de cliente.json.
"""
from __future__ import annotations

import argparse
import io
import json
import re
import sys
from pathlib import Path

RAIZ = Path(__file__).resolve().parents[2]
CLIENTE = RAIZ / "cliente"
RES = RAIZ / "app/src/main/res"

# Tamaños del ícono adaptativo (108 dp) por densidad. El símbolo ocupa el 58 % del
# lienzo, dentro de la zona segura de 66 dp que Android nunca recorta.
DENSIDADES = {"mdpi": 108, "hdpi": 162, "xhdpi": 216, "xxhdpi": 324, "xxxhdpi": 432}
PROPORCION_ICONO = 0.58

# Partes del SQL para el SQL Editor (un archivo de ~470 KB es incómodo de pegar).
# Cada parte es una transacción: o entra completa o no entra nada.
PARTES = {
    "1a_esquema.sql": ("20261020155301", "20261027205054"),
    "1b_esquema.sql": ("20261028022735", "20261028050000"),
    "1c_esquema.sql": ("20261029000100", "20261299999999"),
}

class Error(Exception):
    pass


# ───────────────────────── Lectura y validación ─────────────────────────

HEX = re.compile(r"^#[0-9A-Fa-f]{6}$")
APP_ID = re.compile(r"^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*){2,}$")
SLUG = re.compile(r"^[a-z0-9]+(-[a-z0-9]+)*$")
CORREO = re.compile(r"^[^@\s'\"]+@[^@\s'\"]+\.[^@\s'\"]+$")
TIPOS_PAGO = {"EFECTIVO": "CASH", "ELECTRONICO": "ELECTRONIC"}


def leer_config() -> dict:
    try:
        c = json.loads((CLIENTE / "cliente.json").read_text(encoding="utf-8"))
    except FileNotFoundError:
        raise Error("Falta cliente/cliente.json")
    except json.JSONDecodeError as e:
        raise Error(f"cliente/cliente.json no es JSON válido: {e}")

    def texto(valor, campo, maximo):
        if not isinstance(valor, str) or not valor.strip() or len(valor.strip()) > maximo:
            raise Error(f"{campo}: texto de 1 a {maximo} caracteres")
        if any(ch in valor for ch in "\"\\$\n\r"):
            raise Error(f"{campo}: no puede llevar comillas dobles, \\, $ ni saltos de línea")
        return valor.strip()

    def entero(valor, campo, minimo, maximo):
        if not isinstance(valor, int) or isinstance(valor, bool) or not minimo <= valor <= maximo:
            raise Error(f"{campo}: número entero entre {minimo} y {maximo}")
        return valor

    errores = []

    def tomar(f):
        try:
            return f()
        except Error as e:
            errores.append(str(e))
        except (KeyError, TypeError) as e:
            errores.append(f"falta o está mal el campo {e}")

    r = {}
    r["nombre"] = tomar(lambda: texto(c["nombre"], "nombre", 60))
    r["nombreCorto"] = tomar(lambda: texto(c["nombreCorto"], "nombreCorto", 30))
    r["slug"] = tomar(lambda: c["slug"] if isinstance(c["slug"], str) and SLUG.match(c["slug"]) else
                      (_ for _ in ()).throw(Error("slug: minúsculas, números y guiones (ej. estacionamiento-centro)")))
    a = c.get("android", {})
    r["applicationId"] = tomar(lambda: a["applicationId"] if isinstance(a["applicationId"], str) and APP_ID.match(a["applicationId"])
                               and not a["applicationId"].startswith("com.estacionamiento.app") else
                               (_ for _ in ()).throw(Error("android.applicationId: como cl.empresa.app, único por cliente")))
    r["versionName"] = tomar(lambda: a["versionName"] if re.match(r"^\d+\.\d+\.\d+$", str(a["versionName"])) else
                             (_ for _ in ()).throw(Error("android.versionName: X.Y.Z")))
    r["versionCode"] = tomar(lambda: entero(a["versionCode"], "android.versionCode", 1, 2_000_000_000))
    col = c.get("colores", {})
    for k in ("primario", "oscuro"):
        r[k] = tomar(lambda k=k: col[k].upper() if isinstance(col[k], str) and HEX.match(col[k]) else
                     (_ for _ in ()).throw(Error(f"colores.{k}: color como #1E3A72")))
    s = c.get("supabase", {})
    url = s.get("url", "")
    key = s.get("publishableKey", "")
    if url and not re.match(r"^https://[a-z0-9]{20}\.supabase\.co$", url):
        errores.append("supabase.url: como https://<ref de 20 letras>.supabase.co (o vacío)")
    if key and not key.startswith("sb_publishable_"):
        errores.append("supabase.publishableKey: solo la clave PUBLICABLE (sb_publishable_…), nunca la secreta")
    if "secret" in key or "service_role" in key:
        errores.append("supabase.publishableKey: eso es una clave secreta; no va en la app")
    r["supabaseUrl"], r["supabaseKey"] = url, key
    d = c.get("dueno", {})
    r["duenoCorreo"] = tomar(lambda: d["correo"].strip().lower() if isinstance(d["correo"], str) and CORREO.match(d["correo"].strip()) else
                             (_ for _ in ()).throw(Error("dueno.correo: correo válido")))
    r["duenoNombre"] = tomar(lambda: texto(d["nombre"], "dueno.nombre", 80))
    t = c.get("tarifas", {})
    r["bloque"] = tomar(lambda: entero(t["bloqueMinutos"], "tarifas.bloqueMinutos", 1, 1440))
    r["general"] = tomar(lambda: entero(t["general"], "tarifas.general", 0, 10_000_000))
    # Camión y ticket diario: null = este cliente no los usa (no se crean ni se muestran).
    for k in ("camion", "diario"):
        r[k] = tomar(lambda k=k: None if t.get(k, 0) is None else entero(t[k], f"tarifas.{k}", 0, 10_000_000))
    # Tramos iniciales de la tarifa General (opcional): [{"hasta": 20, "precio": 500}, ...].
    def tramos():
        lista = t.get("tramos") or []
        if not isinstance(lista, list) or len(lista) > 12:
            raise Error("tarifas.tramos: lista de hasta 12 tramos {\"hasta\": minutos, \"precio\": pesos}")
        salida = []
        for i, x in enumerate(lista):
            if not isinstance(x, dict):
                raise Error(f"tarifas.tramos[{i}]: necesita hasta y precio")
            hasta = entero(x.get("hasta"), f"tarifas.tramos[{i}].hasta", 1, 100_000)
            precio = entero(x.get("precio"), f"tarifas.tramos[{i}].precio", 0, 10_000_000)
            if salida and (hasta <= salida[-1][0] or precio < salida[-1][1]):
                raise Error(f"tarifas.tramos[{i}]: cada tramo dura más y no cuesta menos que el anterior")
            salida.append((hasta, precio))
        return salida
    r["tramos"] = tomar(tramos)
    # Envío al servidor siempre activo (sin interruptor en la app). Por defecto: false.
    eo = c.get("envioObligatorio", False)
    if not isinstance(eo, bool):
        errores.append("envioObligatorio: true o false")
    r["envioObligatorio"] = eo is True
    cp = c.get("configDesdePanel", False)
    if not isinstance(cp, bool):
        errores.append("configDesdePanel: true o false")
    r["configDesdePanel"] = cp is True
    medios = c.get("mediosPago")
    if not isinstance(medios, list) or not medios:
        errores.append("mediosPago: lista con al menos un medio")
    else:
        lista, vistos = [], set()
        for i, m in enumerate(medios):
            try:
                nombre = texto(m["nombre"], f"mediosPago[{i}].nombre", 40)
                if "'" in nombre:
                    raise Error(f"mediosPago[{i}].nombre: sin apóstrofos")
                if m["tipo"] not in TIPOS_PAGO:
                    raise Error(f"mediosPago[{i}].tipo: EFECTIVO o ELECTRONICO")
                if nombre.lower() in vistos:
                    raise Error(f"mediosPago: «{nombre}» está repetido")
                vistos.add(nombre.lower())
                lista.append((nombre, m["tipo"]))
            except Error as e:
                errores.append(str(e))
            except (KeyError, TypeError):
                errores.append(f"mediosPago[{i}]: necesita nombre y tipo")
        if not any(t == "EFECTIVO" for _, t in lista):
            errores.append("mediosPago: debe haber un medio EFECTIVO (la caja lo necesita)")
        r["medios"] = lista
    if "'" in (r.get("duenoNombre") or ""):
        errores.append("dueno.nombre: sin apóstrofos")
    if errores:
        raise Error("cliente/cliente.json tiene errores:\n  - " + "\n  - ".join(errores))
    return r


# ───────────────────────── Colores ─────────────────────────

def rgb(h: str) -> tuple[int, int, int]:
    return int(h[1:3], 16), int(h[3:5], 16), int(h[5:7], 16)


def mezclar(h: str, con: str, f: float) -> str:
    a, b = rgb(h), rgb(con)
    return "#" + "".join(f"{round(x + (y - x) * f):02x}" for x, y in zip(a, b))


def contraste(h1: str, h2: str) -> float:
    def lum(h):
        def canal(c):
            c /= 255
            return c / 12.92 if c <= 0.03928 else ((c + 0.055) / 1.055) ** 2.4
        r, g, b = (canal(x) for x in rgb(h))
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    a, b = sorted((lum(h1), lum(h2)), reverse=True)
    return (a + 0.05) / (b + 0.05)


# ───────────────────────── Archivos generados ─────────────────────────

AVISO = "Generado por tools/cliente/aplicar.py desde cliente/cliente.json. No editar a mano."


def kotlin(c: dict) -> str:
    medios = ",\n        ".join(f'"{n}" to PaymentMethodKind.{TIPOS_PAGO[t]}' for n, t in c["medios"])
    return f"""// {AVISO}
package com.estacionamiento.domain.cliente

import com.estacionamiento.domain.model.PaymentMethodKind

/** Datos de este cliente: nombre, colores, tarifas iniciales y medios de pago. */
object Cliente {{
    /** Nombre en tickets, reportes y pantallas. */
    const val NOMBRE = "{c['nombre']}"

    /** Colores de marca como 0xAARRGGBB. */
    const val COLOR_PRIMARIO = 0xFF{c['primario'][1:]}L
    const val COLOR_OSCURO = 0xFF{c['oscuro'][1:]}L

    /** Tarifas que crea «Cargar tarifas iniciales» (pesos chilenos, sin decimales). */
    const val BLOQUE_MINUTOS = {c['bloque']}
    const val PRECIO_GENERAL = {c['general']}L
    const val PRECIO_CAMION = {c['camion'] or 0}L
    const val PRECIO_DIARIO = {c['diario'] or 0}L

    /** Modalidades que usa este cliente (las que no, no se crean ni aparecen al registrar un ingreso). */
    const val USA_CAMION = {'false' if c['camion'] is None else 'true'}
    const val USA_DIARIO = {'false' if c['diario'] is None else 'true'}

    /** Tramos de la tarifa General: (hasta minutos, precio total). Vacío = solo bloques. */
    val TRAMOS: List<Pair<Int, Long>> = listOf({", ".join(f"{h} to {p}L" for h, p in c['tramos'])})

    /** true = el envío al servidor está siempre activo y no se puede apagar en la app. */
    const val ENVIO_OBLIGATORIO = {'true' if c['envioObligatorio'] else 'false'}

    /**
     * true = tarifas y medios de pago se cambian solo en el panel web (el dueño) y el teléfono
     * los descarga solo; en la app quedan de solo lectura.
     */
    const val CONFIG_DESDE_PANEL = {'true' if c['configDesdePanel'] else 'false'}

    /** Medios de pago iniciales, en orden. */
    val MEDIOS_PAGO: List<Pair<String, PaymentMethodKind>> = listOf(
        {medios},
    )
}}
"""


def recursos_android(c: dict) -> str:
    return f"""<?xml version="1.0" encoding="utf-8"?>
<!-- {AVISO} -->
<resources>
    <string name="app_name">{escapar_xml(c['nombreCorto'])}</string>
    <color name="marca_primario">#FF{c['primario'][1:]}</color>
    <color name="ic_launcher_background">#FFFFFFFF</color>
</resources>
"""


def escapar_xml(s: str) -> str:
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("'", "\\'")


def clp(n: int) -> str:
    return "$" + f"{n:,}".replace(",", ".")


def reglas_cobro(c: dict) -> list[str]:
    """Texto de referencia del panel (Tarifas), desde las tarifas de cliente.json."""
    b = c["bloque"]
    out = []
    if c["tramos"]:
        desde = 0
        for i, (hasta, precio) in enumerate(c["tramos"]):
            extra = " (incluye el minuto 0)" if i == 0 else ""
            out.append(f"General: {clp(precio)} de {desde} a {hasta} minutos{extra}.")
            desde = hasta + 1
        ultimo, precio_ultimo = c["tramos"][-1]
        out.append(f"General, después de {ultimo} minutos: {clp(c['general'])} por cada bloque de {b} minutos iniciado.")
        m = ultimo + 2 * b
        total = precio_ultimo + 2 * c["general"]
        h, r = divmod(m, 60)
        dur = f"{h} h {r} min" if h else f"{r} min"
        out.append(f"Ejemplo: {dur} = {clp(total)}.")
    else:
        out.append(f"General: {clp(c['general'])} por cada bloque de {b} minutos iniciado.")
    if c["camion"] is not None:
        out.append(f"Camiones: {clp(c['camion'])} por cada bloque de {b} minutos iniciado.")
    if c["diario"] is not None:
        out.append(f"Ticket diario: {clp(c['diario'])} por las primeras 24 horas.")
    out.append("Minutos de gracia configurables en la app.")
    return out


def marca_ts(c: dict, logo_tam: tuple[int, int]) -> str:
    return f"""// {AVISO}

/** Nombre del negocio en el panel (títulos, cabecera, mensajes). */
export const MARCA_NOMBRE = {json.dumps(c['nombre'], ensure_ascii=False)};
/** Nombre corto (el de la app en el teléfono). */
export const MARCA_NOMBRE_CORTO = {json.dumps(c['nombreCorto'], ensure_ascii=False)};
/** Tamaño real de public/logo.png, para que next/image no lo deforme. */
export const LOGO_ANCHO = {logo_tam[0]};
export const LOGO_ALTO = {logo_tam[1]};
/** Reglas de cobro de referencia (pantalla Tarifas). El panel no calcula con esto. */
export const REGLAS_COBRO: string[] = {json.dumps(reglas_cobro(c), ensure_ascii=False, indent=2)};
/** true si el cliente usa ticket diario (muestra el aviso de después de 24 h). */
export const USA_DIARIO = {'false' if c['diario'] is None else 'true'};
"""


def marca_css(c: dict) -> str:
    p, o = c["primario"].lower(), c["oscuro"].lower()
    return f"""/* {AVISO} */
/* Colores de marca (los mismos que la app). El resto de colores está en globals.css. */
@theme {{
  --color-brand: {p};
  --color-brand-dark: {o};
  --color-brand-tint: {mezclar(p, "#ffffff", 0.85)};
}}
"""


def sql_partes() -> dict[str, str]:
    migraciones = sorted((RAIZ / "supabase/migrations").glob("*.sql"))
    if not migraciones:
        raise Error("No hay migraciones en supabase/migrations")
    salida, usadas = {}, set()
    nombres = list(PARTES)
    for i, (archivo, (desde, hasta)) in enumerate(PARTES.items()):
        elegidas = [m for m in migraciones if desde <= m.name[:14] <= hasta]
        usadas.update(elegidas)
        partes = [
            f"-- {AVISO}",
            f"-- PARTE {i + 1} DE {len(PARTES)} del esquema para un proyecto de Supabase NUEVO y VACÍO.",
            "-- Pegar el archivo COMPLETO en Supabase → SQL Editor → New query → Run.",
            "-- Es una sola transacción: si algo falla no queda nada a medias y se puede volver a pegar.",
            f"-- Incluye: {', '.join(m.stem for m in elegidas)}",
            "",
            "begin;",
            "",
        ]
        if i == 0:
            partes.append(
                "do $plantilla$ begin\n"
                "  if to_regclass('public.profile') is not null then\n"
                "    raise exception 'Esta base ya tiene el esquema (public.profile existe). Este archivo es solo para un proyecto NUEVO.';\n"
                "  end if;\nend $plantilla$;\n"
            )
        else:
            anterior = nombres[i - 1]
            partes.append(
                "do $plantilla$ begin\n"
                f"  if to_regclass('public.profile') is null then\n"
                f"    raise exception 'Primero hay que pegar {anterior}.';\n"
                "  end if;\nend $plantilla$;\n"
            )
        for m in elegidas:
            partes += [f"-- ═════════════ {m.name} ═════════════", m.read_text(encoding="utf-8").rstrip(), ""]
        partes += ["commit;", ""]
        salida[archivo] = "\n".join(partes)
    faltan = [m.name for m in migraciones if m not in usadas]
    if faltan:
        raise Error("Migraciones fuera de las partes (agregar su rango en PARTES): " + ", ".join(faltan))
    return salida


def sql_dueno(c: dict) -> str:
    medios = ",\n    ".join(
        f"('{n}', '{TIPOS_PAGO[t]}', {i + 1})" for i, (n, t) in enumerate(c["medios"])
    )
    return f"""-- {AVISO}
-- PASO 2: crea el perfil del DUEÑO y los medios de pago iniciales.
--
-- Antes de pegarlo:
--   Supabase → Authentication → Users → Add user → Create new user
--   correo: {c['duenoCorreo']}   contraseña: una fuerte (12+)   marcar «Auto Confirm User».
--
-- Después: pegar este archivo completo en SQL Editor → Run. Debe terminar con una fila
-- «dueño creado». Si sale un error, no se guardó nada: leer el mensaje y corregir.
-- Se puede pegar de nuevo sin riesgo: si el dueño ya existe, no hace nada.

begin;

do $plantilla$
declare
  v_id uuid;
begin
  if to_regclass('public.profile') is null then
    raise exception 'Falta el esquema: pegar antes 1a, 1b y 1c.';
  end if;
  select id into v_id from auth.users
   where lower(email) = '{c['duenoCorreo']}' and email_confirmed_at is not null;
  if v_id is null then
    raise exception 'No existe el usuario {c['duenoCorreo']} confirmado. Crearlo en Authentication → Users → Add user (marcar Auto Confirm User).';
  end if;
  if exists (select 1 from public.profile where role = 'OWNER') then
    if exists (select 1 from public.profile where id = v_id and role = 'OWNER') then
      raise notice 'El dueño ya existía: no se cambia nada.';
      return;
    end if;
    raise exception 'Ya hay otro dueño en esta base. No se crea un segundo.';
  end if;
  insert into public.profile (id, display_name, role) values (v_id, '{c['duenoNombre']}', 'OWNER');
end $plantilla$;

insert into public.payment_method (name, kind, sort_order) values
    {medios}
on conflict (name) do nothing;

select p.display_name as "dueño creado", u.email as correo, p.role as rol, p.active as activo,
       (select string_agg(name, ', ' order by sort_order) from public.payment_method) as medios_de_pago
  from public.profile p join auth.users u on u.id = p.id
 where p.role = 'OWNER';

commit;
"""


# ───────────────────────── Imágenes ─────────────────────────

def imagenes(c: dict) -> tuple[dict[Path, bytes], tuple[int, int]]:
    try:
        from PIL import Image
    except ImportError:
        raise Error("Falta Pillow: pip install pillow")
    salida = {}

    def abrir(nombre):
        ruta = CLIENTE / nombre
        if not ruta.exists():
            raise Error(f"Falta cliente/{nombre}")
        im = Image.open(ruta).convert("RGBA")
        caja = im.getbbox()
        if caja is None:
            raise Error(f"cliente/{nombre} está vacío (todo transparente)")
        return im.crop(caja)

    def png(im) -> bytes:
        b = io.BytesIO()
        im.save(b, "PNG", optimize=True)
        return b.getvalue()

    def ajustar(im, ancho_max, alto_max):
        im = im.copy()
        im.thumbnail((ancho_max, alto_max), Image.LANCZOS)
        return im

    logo, iso = abrir("logo.png"), abrir("isologo.png")
    if logo.width < 300 or iso.width < 192 or iso.height < 192:
        raise Error("Logos muy chicos: logo.png de 300 px de ancho o más; isologo.png de 192×192 o más (ideal 1024).")

    logo_web = ajustar(logo, 1200, 1200)
    salida[RAIZ / "web/public/logo.png"] = png(logo_web)
    salida[RAIZ / "web/public/isologo.png"] = png(ajustar(iso, 512, 512))
    salida[RES / "drawable-nodpi/logo_marca.png"] = png(ajustar(logo, 720, 720))
    salida[RES / "drawable-nodpi/isologo_marca.png"] = png(ajustar(iso, 240, 240))
    for densidad, lado in DENSIDADES.items():
        lienzo = Image.new("RGBA", (lado, lado), (0, 0, 0, 0))
        simbolo = ajustar(iso, round(lado * PROPORCION_ICONO), round(lado * PROPORCION_ICONO))
        lienzo.paste(simbolo, ((lado - simbolo.width) // 2, (lado - simbolo.height) // 2), simbolo)
        salida[RES / f"mipmap-{densidad}/ic_launcher_foreground.png"] = png(lienzo)
    return salida, logo_web.size


# ───────────────────────── Principal ─────────────────────────

def generar() -> dict[Path, bytes]:
    c = leer_config()
    archivos, logo_tam = imagenes(c)
    textos = {
        RAIZ / "domain/src/main/kotlin/com/estacionamiento/domain/cliente/Cliente.kt": kotlin(c),
        RES / "values/cliente.xml": recursos_android(c),
        RAIZ / "web/lib/marca.ts": marca_ts(c, logo_tam),
        RAIZ / "web/app/marca.css": marca_css(c),
        RAIZ / "supabase/cliente/2_dueno_y_configuracion.sql": sql_dueno(c),
    }
    for nombre, contenido in sql_partes().items():
        textos[RAIZ / "supabase/cliente" / nombre] = contenido
    archivos.update({ruta: t.encode("utf-8") for ruta, t in textos.items()})
    avisos = []
    if contraste(c["primario"], "#FFFFFF") < 4.5:
        avisos.append(f"colores.primario {c['primario']} es claro: el texto blanco sobre él se lee mal (contraste < 4.5).")
    if contraste(c["oscuro"], "#FFFFFF") < 7:
        avisos.append(f"colores.oscuro {c['oscuro']} debería ser más oscuro (la cabecera del panel lleva texto blanco).")
    if not c["supabaseUrl"] or not c["supabaseKey"]:
        avisos.append("supabase.url / publishableKey vacíos: la app se compila sin servidor (sin cuentas ni envío).")
    if c["duenoCorreo"].endswith("@ejemplo.cl"):
        avisos.append("dueno.correo sigue siendo el de ejemplo.")
    for a in avisos:
        print("AVISO:", a)
    return archivos


def huella_logos() -> str:
    import hashlib
    lineas = []
    for nombre in ("logo.png", "isologo.png"):
        ruta = CLIENTE / nombre
        lineas.append(f"{hashlib.sha256(ruta.read_bytes()).hexdigest() if ruta.exists() else '-'}  {nombre}")
    return "\n".join(lineas) + "\n"


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--verificar", action="store_true", help="no escribe; falla si algo generado está desactualizado")
    args = ap.parse_args()
    try:
        archivos = generar()
    except Error as e:
        print("ERROR:", e, file=sys.stderr)
        return 1
    # Las imágenes dependen de la versión de Pillow: no se comparan byte a byte. Basta con
    # que se hayan generado desde estos mismos logos (huella en cliente/logos.sha256).
    sello = CLIENTE / "logos.sha256"
    huella = huella_logos()
    logos_al_dia = sello.exists() and sello.read_text() == huella
    distintos = []
    for r, datos in archivos.items():
        if r.suffix == ".png":
            if not r.exists() or not logos_al_dia:
                distintos.append(r)
        elif not r.exists() or r.read_bytes() != datos:
            distintos.append(r)
    if args.verificar:
        if distintos or not logos_al_dia:
            print("Desactualizado (correr python3 tools/cliente/aplicar.py y subir el resultado):", file=sys.stderr)
            for r in distintos:
                print("  -", r.relative_to(RAIZ), file=sys.stderr)
            return 1
        print(f"OK: {len(archivos)} archivos generados al día.")
        return 0
    for r in distintos:
        r.parent.mkdir(parents=True, exist_ok=True)
        r.write_bytes(archivos[r])
        print("escrito", r.relative_to(RAIZ))
    sello.write_text(huella)
    print(f"Listo: {len(distintos)} archivos cambiados de {len(archivos)}.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
