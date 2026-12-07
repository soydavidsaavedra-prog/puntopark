// Proxy TCP que agrega latencia fija entre el panel y Supabase, para medir el panel como si
// el servidor estuviera lejos (por ejemplo, Vercel y Supabase en distintas regiones). Solo
// para la CI: no se usa en el panel.
//
//   DESDE=54329 HACIA=127.0.0.1:54321 DEMORA_MS=40 node e2e/latencia.mjs
import net from "node:net";

const port = Number(process.env.DESDE ?? 54329);
const [host, target] = (process.env.HACIA ?? "127.0.0.1:54321").split(":");
const delay = Number(process.env.DEMORA_MS ?? 40);

// Cada tramo de datos sale después de la demora, en orden: un viaje de ida y vuelta suma 2 × demora.
function delayed(from, to) {
  let last = 0;
  from.on("data", (chunk) => {
    const at = Math.max(Date.now() + delay, last);
    last = at;
    setTimeout(() => to.write(chunk), at - Date.now());
  });
  from.on("end", () => setTimeout(() => to.end(), Math.max(0, last - Date.now()) + 1));
  from.on("error", () => to.destroy());
}

net.createServer((client) => {
  const server = net.connect(Number(target), host);
  delayed(client, server);
  delayed(server, client);
}).listen(port, "127.0.0.1", () => console.log(`latencia: ${port} → ${host}:${target}, ${delay} ms por sentido`));
