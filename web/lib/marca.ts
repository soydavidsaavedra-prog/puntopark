// Generado por tools/cliente/aplicar.py desde cliente/cliente.json. No editar a mano.

/** Nombre del negocio en el panel (títulos, cabecera, mensajes). */
export const MARCA_NOMBRE = "PUNTO PARK";
/** Nombre corto (el de la app en el teléfono). */
export const MARCA_NOMBRE_CORTO = "Punto Park";
/** Tamaño real de public/logo.png, para que next/image no lo deforme. */
export const LOGO_ANCHO = 1200;
export const LOGO_ALTO = 1064;
/** Reglas de cobro de referencia (pantalla Tarifas). El panel no calcula con esto. */
export const REGLAS_COBRO: string[] = [
  "General: $500 de 0 a 20 minutos (incluye el minuto 0).",
  "General: $800 de 21 a 40 minutos.",
  "General: $1.500 de 41 a 60 minutos.",
  "General, después de 60 minutos: $500 por cada bloque de 20 minutos iniciado.",
  "Ejemplo: 1 h 40 min = $2.500.",
  "Minutos de gracia configurables en la app."
];
/** true si el cliente usa ticket diario (muestra el aviso de después de 24 h). */
export const USA_DIARIO = false;
