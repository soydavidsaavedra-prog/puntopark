import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { PeriodFilter } from "@/components/PeriodFilter";
import { addDays, parseDay, periodParams, readPeriod, startOfLocalDay } from "@/lib/period";

const iso = (d: Date | null) => d?.toISOString() ?? null;
// 28/10/2026 a las 23:30 en Santiago (UTC−3 en horario de verano).
const lateNight = new Date("2026-10-29T02:30:00Z");

describe("periodo de fechas", () => {
  it("sin parámetros no filtra", () => {
    const p = readPeriod({}, lateNight);
    expect([p.from, p.to, p.error]).toEqual([null, null, null]);
    expect(p.label).toBe("Todas las fechas");
  });

  it("«Hoy» usa el día de Santiago, no el de UTC, con el fin excluido", () => {
    const p = readPeriod({ periodo: "hoy" }, lateNight);
    expect(p.desde).toBe("2026-10-28");
    expect(iso(p.from)).toBe("2026-10-28T03:00:00.000Z");
    expect(iso(p.to)).toBe("2026-10-29T03:00:00.000Z");
    expect(p.label).toBe("Hoy (28/10/2026)");
  });

  it("una fecha exacta cubre el día completo hasta el último instante", () => {
    const p = readPeriod({ desde: "2026-10-15", hasta: "2026-10-15" });
    expect(iso(p.from)).toBe("2026-10-15T03:00:00.000Z");
    expect(iso(p.to)).toBe("2026-10-16T03:00:00.000Z");
    const lastMs = new Date("2026-10-16T02:59:59.999Z");
    expect(lastMs >= p.from! && lastMs < p.to!).toBe(true);
    expect(p.label).toBe("15/10/2026");
  });

  it("los rangos consecutivos no se pisan ni dejan huecos", () => {
    const a = readPeriod({ desde: "2026-10-01", hasta: "2026-10-15" });
    const b = readPeriod({ desde: "2026-10-16", hasta: "2026-10-31" });
    expect(iso(a.to)).toBe(iso(b.from));
  });

  it("días del cambio de hora en Chile: 25 h en abril y 23 h en septiembre", () => {
    const hours = (day: string) => (startOfLocalDay(addDays(day, 1)).getTime() - startOfLocalDay(day).getTime()) / 3_600_000;
    expect(hours("2026-04-04")).toBe(25);
    expect(hours("2026-09-06")).toBe(23);
    expect(hours("2026-10-15")).toBe(24);
    // El 6 de septiembre empieza a la 01:00 local.
    expect(iso(startOfLocalDay("2026-09-06"))).toBe("2026-09-06T04:00:00.000Z");
  });

  it("«Ayer» cruza el cambio de año y «Esta semana» empieza el lunes aunque sea otro mes", () => {
    const newYear = new Date("2027-01-01T15:00:00Z");
    expect(readPeriod({ periodo: "ayer" }, newYear).desde).toBe("2026-12-31");
    const sunday = new Date("2026-11-01T15:00:00Z");
    const week = readPeriod({ periodo: "semana" }, sunday);
    expect([week.desde, week.hasta]).toEqual(["2026-10-26", "2026-11-01"]);
    const month = readPeriod({ periodo: "mes" }, sunday);
    expect([month.desde, month.hasta]).toEqual(["2026-11-01", "2026-11-01"]);
  });

  it("solo «desde» o solo «hasta» dejan abierto el otro extremo", () => {
    const d = readPeriod({ desde: "2026-10-01" });
    expect([iso(d.from), d.to]).toEqual(["2026-10-01T03:00:00.000Z", null]);
    expect(d.label).toBe("Desde el 01/10/2026");
    const h = readPeriod({ hasta: "2026-10-01" });
    expect([h.from, iso(h.to)]).toEqual([null, "2026-10-02T03:00:00.000Z"]);
  });

  it("las fechas mandan sobre el atajo y las inválidas no filtran", () => {
    expect(readPeriod({ periodo: "hoy", desde: "2026-01-02" }).desde).toBe("2026-01-02");
    for (const bad of [{ desde: "2026-02-30" }, { hasta: "29/10/2026" }, { desde: "1999-01-01" }, { periodo: "siempre", desde: "x" }]) {
      const p = readPeriod(bad);
      expect(p.error).not.toBeNull();
      expect([p.from, p.to]).toEqual([null, null]);
    }
    expect(readPeriod({ desde: "2026-10-10", hasta: "2026-10-01" }).error).toMatch(/posterior/);
    expect(readPeriod({ periodo: "siempre" }).error).toBeNull();
  });

  it("valida días reales, también años bisiestos", () => {
    expect(parseDay("2028-02-29")).toBe("2028-02-29");
    expect(parseDay("2026-02-29")).toBeNull();
    expect(parseDay("2026-13-01")).toBeNull();
  });

  it("la paginación conserva el periodo", () => {
    expect(periodParams(readPeriod({ periodo: "mes" }))).toEqual({ periodo: "mes" });
    expect(periodParams(readPeriod({ desde: "2026-10-01", hasta: "2026-10-02" }))).toEqual({ desde: "2026-10-01", hasta: "2026-10-02" });
    expect(periodParams(readPeriod({}))).toEqual({ desde: undefined, hasta: undefined });
  });
});

describe("selector de periodo", () => {
  it("muestra el periodo activo, la fecha que filtra y atajos que conservan los demás filtros", () => {
    const html = renderToStaticMarkup(
      createElement(PeriodFilter, { period: readPeriod({ periodo: "semana" }, lateNight), base: "/estadias", keep: { estado: "CLOSED", patente: "" }, field: "fecha de salida" }),
    );
    expect(html).toContain("Esta semana (26/10/2026 al 28/10/2026)");
    expect(html).toContain("por fecha de salida");
    expect(html).toContain('href="/estadias?estado=CLOSED&amp;periodo=hoy"');
    expect(html).toContain('href="/estadias?estado=CLOSED"'); // Quitar fechas
    expect(html).toContain('href="/estadias"'); // Restablecer
    expect(html).toContain('value="2026-10-26"');
  });

  it("explica una fecha inválida", () => {
    const html = renderToStaticMarkup(createElement(PeriodFilter, { period: readPeriod({ desde: "2026-02-31" }), base: "/pagos", keep: {}, field: "fecha de pago" }));
    expect(html).toContain('role="alert"');
    expect(html).toContain("Todas las fechas");
  });
});
