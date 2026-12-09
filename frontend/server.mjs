import http from "node:http";
import { readFile } from "node:fs/promises";

const backend = new URL(process.env.BACKEND_URL || "http://127.0.0.1:4174");
const dist = new URL("./dist/", import.meta.url);
const types = { js: "text/javascript", css: "text/css", html: "text/html" };
const server = http.createServer(async (req, res) => {
  const path = req.url.split("?")[0];
  if (path.startsWith("/api/")) {
    if (
      req.headers.origin &&
      req.headers.origin !== "http://" + req.headers.host &&
      req.headers.origin !== "https://" + req.headers.host
    ) {
      res.writeHead(403);
      res.end();
      return;
    }
    const upstream = http.request(
      backend,
      {
        method: req.method,
        path: req.url,
        headers: {
          "content-type":
            req.headers["content-type"] || "application/octet-stream",
        },
      },
      (reply) => {
        res.writeHead(reply.statusCode, reply.headers);
        reply.pipe(res);
      },
    );
    upstream.on("error", () => {
      if (!res.headersSent)
        res.writeHead(502, { "Content-Type": "application/json" });
      res.end('{"error":"network"}');
    });
    res.on("close", () => {
      if (!res.writableEnded) upstream.destroy();
    });
    req.pipe(upstream);
    return;
  }
  const entry = path === "/" || path === "/index.html";
  const asset = path.match(/^\/assets\/([a-zA-Z0-9_.-]+\.(js|css))$/);
  if (req.method !== "GET" || (!entry && !asset)) {
    res.writeHead(404);
    res.end();
    return;
  }
  try {
    const data = await readFile(
      new URL(entry ? "index.html" : "assets/" + asset[1], dist),
    );
    res.writeHead(200, {
      "Content-Type": types[entry ? "html" : asset[2]] + "; charset=utf-8",
      "Cache-Control": entry
        ? "no-store"
        : "public, max-age=31536000, immutable",
      "X-Content-Type-Options": "nosniff",
    });
    res.end(data);
  } catch (error) {
    res.writeHead(error.code === "ENOENT" ? 404 : 500);
    res.end();
  }
});
// Tunnel only the local speech socket. Preserve the browser origin for the backend check.
server.on("upgrade", (req, socket, head) => {
  const origin = req.headers.origin;
  if (
    req.url !== "/api/speech/stream" ||
    (origin &&
      origin !== "http://" + req.headers.host &&
      origin !== "https://" + req.headers.host)
  ) {
    socket.end("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n");
    return;
  }
  const upstream = http.request(backend, {
    method: "GET",
    path: req.url,
    headers: {
      host: req.headers.host,
      connection: "Upgrade",
      upgrade: "websocket",
      "sec-websocket-version": req.headers["sec-websocket-version"] ?? "13",
      "sec-websocket-key": req.headers["sec-websocket-key"] ?? "",
      ...(origin ? { origin } : {}),
    },
  });
  upstream.on("upgrade", (reply, peer, leftover) => {
    socket.write(
      "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " +
        reply.headers["sec-websocket-accept"] +
        "\r\n\r\n",
    );
    if (head.length) peer.write(head);
    if (leftover.length) socket.write(leftover);
    peer.on("error", () => socket.destroy());
    peer.on("close", () => socket.destroy());
    socket.on("close", () => peer.destroy());
    socket.pipe(peer).pipe(socket);
  });
  upstream.on("response", (reply) => {
    reply.resume();
    socket.end("HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\n\r\n");
  });
  upstream.on("error", () => socket.destroy());
  socket.on("error", () => upstream.destroy());
  socket.on("close", () => upstream.destroy());
  upstream.end();
});
server.listen(Number(process.env.PORT || 4173), "127.0.0.1", () =>
  console.log("TingCue web http://127.0.0.1:" + server.address().port),
);
