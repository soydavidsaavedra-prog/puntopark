"use client";

import { useState, type InputHTMLAttributes } from "react";

/**
 * Campo de contraseña con visor: oculto al empezar; «Ver» muestra lo escrito para revisarlo y
 * «Ocultar» lo vuelve a tapar. No cambia lo que se envía.
 */
export function PasswordInput({ className = "", ...props }: Omit<InputHTMLAttributes<HTMLInputElement>, "type">) {
  const [visible, setVisible] = useState(false);
  return (
    <span className="relative mt-1 block">
      {/* El margen superior lo pone el contenedor: el botón queda centrado en el campo. */}
      <input {...props} type={visible ? "text" : "password"} className={`${className.replace(/\bmt-\S+/g, "")} pr-20`} />
      <button
        type="button"
        onClick={() => setVisible((v) => !v)}
        aria-pressed={visible}
        aria-label={visible ? "Ocultar contraseña" : "Ver contraseña"}
        className="absolute inset-y-0 right-0 rounded-r-lg px-3 text-sm font-medium text-brand hover:text-brand-dark focus-visible:outline-2 focus-visible:outline-brand"
      >
        {visible ? "Ocultar" : "Ver"}
      </button>
    </span>
  );
}
