import type { Metadata } from "next";
import { requireStaff } from "@/lib/auth";
import { ROLE_LABEL } from "@/lib/roles";
import { PasswordForm } from "./PasswordForm";

export const metadata: Metadata = { title: "Mi cuenta" };

export default async function Account() {
  const staff = await requireStaff();
  return (
    <>
      <h1 className="mb-1 text-xl font-semibold text-brand-dark">Mi cuenta</h1>
      <p className="mb-6 text-sm text-ink-soft">
        {staff.profile.display_name} · {ROLE_LABEL[staff.role]} · {staff.email}
      </p>
      <h2 className="mb-2 text-sm font-semibold text-brand-dark">Cambiar contraseña</h2>
      <p className="mb-4 max-w-prose text-sm text-ink-soft">La misma contraseña sirve para el panel y para la app.</p>
      <PasswordForm />
    </>
  );
}
