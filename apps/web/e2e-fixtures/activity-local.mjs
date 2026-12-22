import { generateKeyPairSync, randomUUID, sign } from "node:crypto";
import { readFileSync } from "node:fs";
import { createServer, request } from "node:http";
import { createServer as createSecureServer } from "node:https";

const [certificate, keyFile] = process.argv.slice(2);
const host = "127.0.0.1";
const issuer = "http://127.0.0.1:18204";
const webOrigin = "http://localhost:15700";
const upstream = { hostname: host, port: 18085 };
const clientId = "browserTest";
const { privateKey, publicKey } = generateKeyPairSync("rsa", { modulusLength: 2048 });
const key = { ...publicKey.export({ format: "jwk" }), kid: "activity-fixture", alg: "RS256", use: "sig" };
const encode = data => Buffer.from(JSON.stringify(data)).toString("base64url");

function issueToken(subject) {
  const iat = Math.floor(Date.now() / 1000);
  const content = encode({ alg: "RS256", kid: key.kid }) + "." + encode({
    iss: issuer, sub: subject, iat, exp: iat + 900, client_id: clientId, token_use: "access",
  });
  return content + "." + sign("RSA-SHA256", Buffer.from(content), privateKey).toString("base64url");
}

createServer((req, res) => {
  const json = {
    "/.well-known/openid-configuration": { issuer, jwks_uri: issuer + "/jwks" },
    "/jwks": { keys: [key] },
  }[req.url];
  const response = req.url === "/accounts" ? Array.from({ length: 4 }, () => randomUUID()).map(subject => ({ subject, token: issueToken(subject) })) : json;
  res.writeHead(response ? 200 : 404, { "content-type": "application/json", "cache-control": "no-store" });
  res.end(JSON.stringify(response ?? {}));
}).listen(18204, host);

const cors = {
  "access-control-allow-origin": webOrigin,
  "access-control-allow-methods": "GET, POST, PATCH, OPTIONS",
  "access-control-allow-headers": "Authorization, Content-Type, Idempotency-Key",
  "access-control-expose-headers": "X-Correlation-Id",
  vary: "Origin",
};
const gateway = createSecureServer({ cert: readFileSync(certificate), key: readFileSync(keyFile) }, (req, res) => {
  const { origin, ...headers } = req.headers;
  if (origin && origin !== webOrigin) return res.writeHead(403).end();
  if (req.method === "OPTIONS") return res.writeHead(204, cors).end();
  const outgoing = request({ ...upstream, path: req.url, method: req.method, headers }, incoming => {
    res.writeHead(incoming.statusCode, { ...incoming.headers, ...cors });
    incoming.pipe(res);
  });
  outgoing.on("error", () => {
    if (!res.headersSent) res.writeHead(502, cors);
    res.end();
  });
  req.pipe(outgoing);
});

gateway.on("upgrade", (req, browser, head) => {
  if (req.url !== "/ws" || req.headers.origin !== webOrigin) {
    return browser.end("HTTP/1.1 403 Forbidden\r\n\r\n");
  }
  const outgoing = request({ ...upstream, path: req.url, headers: req.headers });
  outgoing.on("upgrade", (response, spring, springHead) => {
    let headers = "HTTP/1.1 101 Switching Protocols\r\n";
    for (let index = 0; index < response.rawHeaders.length; index += 2) {
      headers += response.rawHeaders[index] + ": " + response.rawHeaders[index + 1] + "\r\n";
    }
    browser.write(headers + "\r\n");
    if (springHead.length) browser.write(springHead);
    if (head.length) spring.write(head);
    browser.pipe(spring).pipe(browser);
    browser.on("error", () => spring.destroy());
    spring.on("error", () => browser.destroy());
  });
  outgoing.on("response", response => { response.resume(); browser.destroy(); });
  outgoing.on("error", () => browser.destroy());
  outgoing.end();
});

gateway.listen(18443, host);
