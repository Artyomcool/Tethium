const ID = /^[A-Za-z0-9_-]{32,86}$/;

async function ticket(secret, room, role) {
  const key = await crypto.subtle.importKey("raw", new TextEncoder().encode(secret), { name:"HMAC", hash:"SHA-256" }, false, ["sign"]);
  const signed = new Uint8Array(await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(`${room}\n${role}`)));
  return btoa(String.fromCharCode(...signed)).replaceAll("+", "-").replaceAll("/", "_").replace(/=+$/, "");
}

function denied(status = 401, message = "denied") {
  return new Response(JSON.stringify({ error: message }), {
    status,
    headers: { "content-type": "application/json", "cache-control": "no-store" }
  });
}

// Published pages: https://<worker>/p/<project>/<page>/... reaches the laptop that holds the pages socket. Access is
// checked there, by keys the laptop issues; the worker only carries requests.
// Addresses are /<project>/<page>/...; the older /p/<project>/<page>/... keeps working. "v1", "health" and "p" are reserved.
const PAGE = /^(?:\/p)?\/((?!v1\/|health\/|p\/)[a-z0-9][a-z0-9-]{0,60})\/([a-z0-9][a-z0-9-]{0,40})(\/.*)?$/;
const PAGE_LOGIN = /^(?:\/p)?\/_login$/;
const PAGE_HOST = /^\/v1\/pages\/(main)$/;
const PAGE_ROOM = "main";
const CHUNK = 512 * 1024, MAX_REQUEST = 16 * 1024 * 1024;
const REQ_HEAD = 1, REQ_BODY = 2, REQ_END = 3, RES_HEAD = 4, RES_BODY = 5, RES_END = 6, RES_ERROR = 7;
const DROP = new Set(["connection", "keep-alive", "transfer-encoding", "upgrade", "content-length", "te", "trailer", "proxy-authorization", "proxy-connection"]);

function frame(type, id, payload) {
  const out = new Uint8Array(5 + payload.length);
  out[0] = type; new DataView(out.buffer).setUint32(1, id); out.set(payload, 5);
  return out;
}

function pageError(status, text) {
  return new Response(`<!doctype html><meta charset="utf-8"><title>${status}</title><p style="font:16px system-ui;margin:3em">${text}</p>`,
    { status, headers: { "content-type": "text/html; charset=utf-8", "cache-control": "no-store", "referrer-policy": "no-referrer" } });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === "/health") return Response.json({ ok: true, protocol: 1 });
    const pageHost = url.pathname.match(PAGE_HOST);
    if (pageHost) {
      if (request.headers.get("upgrade")?.toLowerCase() !== "websocket") return denied(404, "not_found");
      const supplied = request.headers.get("x-tethium-ticket") || "", expected = env.GATEWAY_ADMISSION && await ticket(env.GATEWAY_ADMISSION, pageHost[1], "pages");
      if (!expected || supplied.length !== expected.length || supplied !== expected) return denied();
      return env.PAGES.getByName(pageHost[1]).fetch(request);
    }
    const page = url.pathname.match(PAGE);
    if (page || PAGE_LOGIN.test(url.pathname)) {
      if (request.headers.get("upgrade")) return pageError(400, "WebSocket через опубликованную страницу не поддерживается.");
      if (page && page[3] === undefined) return Response.redirect(`${url.origin}${url.pathname}/${url.search}`, 301);
      return env.PAGES.getByName(PAGE_ROOM).fetch(request);
    }
    const match = url.pathname.match(/^\/v1\/connect\/([A-Za-z0-9_-]+)$/);
    if (!match || request.headers.get("upgrade")?.toLowerCase() !== "websocket") return denied(404, "not_found");
    const room = match[1], role = request.headers.get("x-tethium-role"), auth = request.headers.get("x-tethium-auth");
    if (!ID.test(room) || !ID.test(auth || "") || (role !== "host" && role !== "phone")) return denied(400, "bad_handshake");
    const supplied = request.headers.get("x-tethium-ticket") || "", expected = env.GATEWAY_ADMISSION && await ticket(env.GATEWAY_ADMISSION, room, role);
    if (!expected || supplied.length !== expected.length || supplied !== expected) return denied();
    return env.LINKS.getByName(room).fetch(request);
  }
};

export class LinkRoom {
  constructor(ctx) { this.ctx = ctx; }

  async fetch(request) {
    const role = request.headers.get("x-tethium-role"), auth = request.headers.get("x-tethium-auth");
    let expected = await this.ctx.storage.get("auth");
    if (!expected) {
      if (role !== "host") return denied(409, "host_not_registered");
      await this.ctx.storage.put("auth", auth); expected = auth;
    }
    if (auth !== expected) return denied();
    const pair = new WebSocketPair(), client = pair[0], server = pair[1];
    for (const old of this.ctx.getWebSockets(role)) old.close(4001, "replaced");
    this.ctx.acceptWebSocket(server, [role]);
    server.serializeAttachment({ role });
    return new Response(null, { status: 101, webSocket: client });
  }

  webSocketMessage(source, message) {
    if (typeof message === "string" && message === "@tethium-host-probe") {
      source.send("@tethium-host-ok");
      return;
    }
    const role = source.deserializeAttachment()?.role;
    const target = role === "host" ? "phone" : "host";
    for (const socket of this.ctx.getWebSockets(target)) {
      try { socket.send(message); } catch { /* closing peer */ }
    }
  }

  // The socket is already closed when this callback runs. In particular 1006 is
  // reserved and must never be passed back to WebSocket.close().
  webSocketClose() {}
  webSocketError(socket) { socket.close(1011, "relay_error"); }
}

/** One laptop's published pages: browser requests go over the laptop's socket, answers stream back in chunks. */
export class PagesRoom {
  constructor(ctx) { this.ctx = ctx; this.pending = new Map(); this.next = 1; }

  async fetch(request) {
    if (request.headers.get("upgrade")?.toLowerCase() === "websocket") {
      const pair = new WebSocketPair();
      for (const old of this.ctx.getWebSockets("pages")) old.close(4001, "replaced");
      this.ctx.acceptWebSocket(pair[1], ["pages"]);
      return new Response(null, { status: 101, webSocket: pair[0] });
    }
    const host = this.ctx.getWebSockets("pages")[0];
    if (!host) return pageError(503, "Ноутбук с этой страницей сейчас не в сети.");
    const url = new URL(request.url), encoder = new TextEncoder();
    let head = `${request.method} ${url.pathname}${url.search}\n`;
    for (const [name, value] of request.headers) if (!DROP.has(name) && !name.startsWith("cf-")) head += `${name}: ${value}\n`;
    const parts = []; let size = 0;
    if (request.body) {
      const reader = request.body.getReader();
      for (;;) {
        const { done, value } = await reader.read(); if (done) break;
        size += value.length; if (size > MAX_REQUEST) return pageError(413, "Слишком большой запрос.");
        parts.push(value);
      }
    }
    const id = this.next = (this.next % 0xFFFFFFFF) + 1;
    return new Promise(resolve => {
      const entry = { resolve, writer: null, timer: setTimeout(() => this.fail(id, 504, "Ноутбук не ответил вовремя."), 60000) };
      this.pending.set(id, entry);
      try {
        host.send(frame(REQ_HEAD, id, encoder.encode(head)));
        for (const part of parts) for (let at = 0; at < part.length; at += CHUNK) host.send(frame(REQ_BODY, id, part.subarray(at, at + CHUNK)));
        host.send(frame(REQ_END, id, new Uint8Array(0)));
      } catch { this.fail(id, 502, "Связь с ноутбуком прервалась."); }
    });
  }

  fail(id, status, text) {
    const entry = this.pending.get(id); if (!entry) return;
    this.pending.delete(id); clearTimeout(entry.timer);
    if (entry.writer) entry.writer.abort(text).catch(() => {}); else entry.resolve(pageError(status, text));
  }

  webSocketMessage(source, message) {
    if (typeof message === "string") { if (message === "@tethium-host-probe") source.send("@tethium-host-ok"); return; }
    const bytes = new Uint8Array(message); if (bytes.length < 5) return;
    const type = bytes[0], id = new DataView(bytes.buffer, bytes.byteOffset).getUint32(1), payload = bytes.subarray(5);
    const entry = this.pending.get(id); if (!entry) return;
    if (type === RES_HEAD) {
      const lines = new TextDecoder().decode(payload).split("\n"), headers = new Headers();
      for (const line of lines.slice(1)) { const at = line.indexOf(":"); if (at > 0 && !DROP.has(line.slice(0, at).trim().toLowerCase())) headers.append(line.slice(0, at).trim(), line.slice(at + 1).trim()); }
      if (!headers.has("referrer-policy")) headers.set("referrer-policy", "no-referrer");
      headers.set("x-robots-tag", "noindex");
      const status = parseInt(lines[0], 10) || 502, empty = status === 204 || status === 304;
      clearTimeout(entry.timer);
      if (empty) { this.pending.delete(id); entry.resolve(new Response(null, { status, headers })); return; }
      const { readable, writable } = new TransformStream();
      entry.writer = writable.getWriter();
      entry.resolve(new Response(readable, { status, headers }));
    } else if (type === RES_BODY) {
      entry.writer?.write(payload.slice()).catch(() => {});
    } else if (type === RES_END) {
      this.pending.delete(id); entry.writer?.close().catch(() => {});
    } else if (type === RES_ERROR) {
      this.fail(id, 502, new TextDecoder().decode(payload) || "Ошибка на ноутбуке.");
    }
  }

  webSocketClose() { for (const id of [...this.pending.keys()]) this.fail(id, 502, "Связь с ноутбуком прервалась."); }
  webSocketError(socket) { socket.close(1011, "relay_error"); }
}
