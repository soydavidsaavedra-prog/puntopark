import type { Metadata } from "next";
import "./globals.css";
import { MARCA_NOMBRE } from "@/lib/marca";

export const metadata: Metadata = {
  title: { default: `${MARCA_NOMBRE} · Panel`, template: `%s · ${MARCA_NOMBRE}` },
  description: `Panel administrativo de ${MARCA_NOMBRE} para el dueño y la supervisora.`,
  robots: { index: false, follow: false },
  icons: { icon: "/isologo.png" },
};

export default function RootLayout({ children }: { children: React.ReactNode }) {
  return (
    <html lang="es">
      <body className="min-h-dvh font-sans antialiased">{children}</body>
    </html>
  );
}
