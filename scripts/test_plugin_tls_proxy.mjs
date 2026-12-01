#!/usr/bin/env node
// Test-only HTTPS terminator for a disposable loopback backend. Never expose this proxy.
import fs from 'node:fs';
import http from 'node:http';
import https from 'node:https';

const keyPath = process.env.TEST_TLS_KEY;
const certPath = process.env.TEST_TLS_CERT;
const host = process.env.TEST_TLS_HOST ?? '127.0.0.1';
const port = Number(process.env.TEST_TLS_PORT ?? '18443');
const upstream = new URL(process.env.TEST_HTTP_UPSTREAM ?? 'http://127.0.0.1:18082');

if (!keyPath || !certPath || host !== '127.0.0.1' || upstream.hostname !== '127.0.0.1' || upstream.protocol !== 'http:') {
  throw new Error('This test proxy requires local TLS files and loopback-only endpoints.');
}
if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error('Invalid TEST_TLS_PORT.');

const server = https.createServer({ key: fs.readFileSync(keyPath), cert: fs.readFileSync(certPath) }, (request, response) => {
  const headers = { ...request.headers, host: upstream.host };
  delete headers.connection;
  const forwarded = http.request({
    hostname: upstream.hostname,
    port: upstream.port,
    method: request.method,
    path: request.url,
    headers,
  }, (result) => {
    const responseHeaders = { ...result.headers };
    delete responseHeaders.connection;
    response.writeHead(result.statusCode ?? 502, responseHeaders);
    result.pipe(response);
  });
  forwarded.on('error', () => {
    if (!response.headersSent) response.writeHead(502, { 'content-type': 'text/plain; charset=utf-8' });
    response.end('Synthetic test backend unavailable.');
  });
  request.pipe(forwarded);
});

server.listen(port, host, () => process.stdout.write(`Loopback HTTPS test proxy listening on ${host}:${port}\n`));
for (const signal of ['SIGINT', 'SIGTERM']) {
  process.on(signal, () => server.close(() => process.exit(0)));
}
