/** Cliente de Supabase falso: registra cada llamada del constructor de consultas y responde lo que diga la prueba. */
export type Call = [method: string, ...args: unknown[]];

export interface FakeResponse {
  data?: unknown;
  error?: { code?: string; message?: string; status?: number } | null;
  count?: number | null;
}

export class FakeQuery implements PromiseLike<FakeResponse> {
  calls: Call[] = [];
  constructor(
    readonly table: string,
    private readonly respond: (q: FakeQuery) => FakeResponse,
  ) {}
  private add(method: string, args: unknown[]) {
    this.calls.push([method, ...args]);
    return this;
  }
  select(...a: unknown[]) { return this.add("select", a); }
  eq(...a: unknown[]) { return this.add("eq", a); }
  in(...a: unknown[]) { return this.add("in", a); }
  gte(...a: unknown[]) { return this.add("gte", a); }
  lt(...a: unknown[]) { return this.add("lt", a); }
  lte(...a: unknown[]) { return this.add("lte", a); }
  ilike(...a: unknown[]) { return this.add("ilike", a); }
  like(...a: unknown[]) { return this.add("like", a); }
  not(...a: unknown[]) { return this.add("not", a); }
  order(...a: unknown[]) { return this.add("order", a); }
  limit(...a: unknown[]) { return this.add("limit", a); }
  range(...a: unknown[]) { return this.add("range", a); }
  maybeSingle() { return this.add("maybeSingle", []); }
  then<A = FakeResponse, B = never>(ok?: ((v: FakeResponse) => A | PromiseLike<A>) | null, ko?: ((e: unknown) => B | PromiseLike<B>) | null): PromiseLike<A | B> {
    const r = this.respond(this);
    return Promise.resolve({ data: r.data ?? null, error: r.error ?? null, count: r.count ?? null }).then(ok, ko);
  }
}

export function fakeSupabase(opts: {
  user?: { id: string; email?: string } | null;
  /** Error de Auth al validar la sesión (por ejemplo, servicio caído). */
  authError?: { name: string; message: string; status?: number };
  respond?: (q: FakeQuery) => FakeResponse;
  rpc?: (fn: string, args: unknown) => FakeResponse;
}) {
  const queries: FakeQuery[] = [];
  const rpcCalls: [string, unknown][] = [];
  const client = {
    auth: {
      getUser: async () =>
        opts.authError
          ? { data: { user: null }, error: opts.authError }
          : { data: { user: opts.user ?? null }, error: opts.user ? null : { name: "AuthSessionMissingError", message: "Auth session missing!", status: 400 } },
      signInWithPassword: async () => ({ data: {}, error: null }),
      signOut: async () => ({ error: null }),
    },
    from: (table: string) => {
      const q = new FakeQuery(table, opts.respond ?? (() => ({ data: [] })));
      queries.push(q);
      return q;
    },
    rpc: async (fn: string, args: unknown) => {
      rpcCalls.push([fn, args]);
      const r = opts.rpc?.(fn, args) ?? { data: {} };
      return { data: r.data ?? null, error: r.error ?? null };
    },
  };
  return { client, queries, rpcCalls };
}
