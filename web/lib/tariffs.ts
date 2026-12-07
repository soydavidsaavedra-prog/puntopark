import { parseSnapshot, type TariffSnapshot } from "@/lib/snapshot";

export interface SnapshotUse {
  key: string;
  snapshot: TariffSnapshot;
  count: number;
  lastUsed: string;
}

/** Agrupa las instantáneas de tarifa iguales (nombre, modalidad, precio, unidad, gracia) con su último uso. */
export function groupSnapshots(rows: { tariff_snapshot: string; entry_at: string }[]): { uses: SnapshotUse[]; unreadable: number } {
  const map = new Map<string, SnapshotUse>();
  let unreadable = 0;
  for (const r of rows) {
    const s = parseSnapshot(r.tariff_snapshot);
    if (!s) {
      unreadable += 1;
      continue;
    }
    const key = [s.name, s.quickMode ?? "", s.mode ?? "", s.priceClp ?? "", s.unitMinutes ?? "", s.graceMinutes ?? "", s.graceMode ?? ""].join("|");
    const cur = map.get(key);
    if (cur) {
      cur.count += 1;
      if (r.entry_at > cur.lastUsed) cur.lastUsed = r.entry_at;
    } else {
      map.set(key, { key, snapshot: s, count: 1, lastUsed: r.entry_at });
    }
  }
  return { uses: [...map.values()].sort((a, b) => b.lastUsed.localeCompare(a.lastUsed)), unreadable };
}
