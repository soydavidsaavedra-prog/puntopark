/** Error de consulta convertido a un texto que la persona puede entender y actuar. */
export interface QueryProblem {
  kind: "permiso" | "sesion" | "conexion" | "otro";
  message: string;
}

interface ErrorLike {
  code?: string | null;
  message?: string | null;
  status?: number | null;
}

export function describeError(error: ErrorLike | null | undefined): QueryProblem | null {
  if (!error) return null;
  const code = error.code ?? "";
  const message = error.message ?? "";
  if (code === "PGRST301" || code === "PGRST303" || /jwt expired|invalid jwt|session.*(expired|missing)/i.test(message) || error.status === 401) {
    return { kind: "sesion", message: "Tu sesión venció. Vuelve a iniciar sesión." };
  }
  if (code === "42501" || error.status === 403 || /permission denied|insufficient_privilege/i.test(message)) {
    return { kind: "permiso", message: "Tu rol no tiene permiso para esto (lo decide el servidor)." };
  }
  if (/fetch failed|network|ECONNREFUSED|ENOTFOUND|timed? ?out/i.test(message)) {
    return { kind: "conexion", message: "No se pudo conectar con el servidor. Revisa la conexión e inténtalo de nuevo." };
  }
  return { kind: "otro", message: message ? `El servidor respondió: ${message}` : "Error desconocido del servidor." };
}

/**
 * Texto para el resultado de una acción (función del servidor). Las funciones explican en
 * español por qué rechazan; ese motivo se muestra tal cual salvo en errores de sesión o red.
 */
export function actionErrorText(error: ErrorLike | null | undefined, fallback: string): string {
  const problem = describeError(error);
  if (!problem) return fallback;
  if ((problem.kind === "permiso" || problem.kind === "otro") && error?.message) return error.message;
  return problem.message;
}
