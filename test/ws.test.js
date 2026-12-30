'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const crypto = require('node:crypto');
const { WebSocketServer } = require('../lib/ws');

function waitOpen(ws) {
  return new Promise((resolve, reject) => {
    ws.addEventListener('open', () => resolve(), { once: true });
    ws.addEventListener('error', (err) => reject(err), { once: true });
  });
}

function nextMessage(ws) {
  return new Promise((resolve, reject) => {
    const onMsg = (evt) => {
      cleanup();
      resolve(evt.data);
    };
    const onErr = (err) => {
      cleanup();
      reject(err);
    };
    const cleanup = () => {
      ws.removeEventListener('message', onMsg);
      ws.removeEventListener('error', onErr);
    };
    ws.addEventListener('message', onMsg);
    ws.addEventListener('error', onErr);
  });
}

test('WebSocketServer broadcasts JSON text and >80KB binary frames intact', async () => {
  const server = http.createServer();
  const wss = new WebSocketServer({ server, path: '/ws', heartbeatMs: 60000 });

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  const url = `ws://127.0.0.1:${port}/ws`;

  const receivedByServer = [];
  wss.on('connection', (client) => {
    client.on('message', (data, isBinary) => {
      receivedByServer.push({ data, isBinary });
      if (!isBinary) wss.broadcastJson({ echo: JSON.parse(data) });
    });
  });

  const c1 = new WebSocket(url);
  const c2 = new WebSocket(url);
  c1.binaryType = 'arraybuffer';
  c2.binaryType = 'arraybuffer';

  await Promise.all([waitOpen(c1), waitOpen(c2)]);
  assert.equal(wss.clients.size, 2);

  // Text JSON roundtrip + broadcast
  const p1 = nextMessage(c1);
  const p2 = nextMessage(c2);
  c1.send(JSON.stringify({ type: 'pingState', groundSnow: 0.85 }));
  const [m1, m2] = await Promise.all([p1, p2]);
  assert.deepEqual(JSON.parse(m1), { echo: { type: 'pingState', groundSnow: 0.85 } });
  assert.deepEqual(JSON.parse(m2), { echo: { type: 'pingState', groundSnow: 0.85 } });

  // >80KB binary JPEG-like payload broadcast
  const payload = crypto.randomBytes(92 * 1024);
  payload[0] = 0xff;
  payload[1] = 0xd8;
  payload[payload.length - 2] = 0xff;
  payload[payload.length - 1] = 0xd9;

  const b1 = nextMessage(c1);
  const b2 = nextMessage(c2);
  wss.broadcastBinary(payload);
  const [r1, r2] = await Promise.all([b1, b2]);
  assert.equal(Buffer.from(r1).equals(payload), true);
  assert.equal(Buffer.from(r2).equals(payload), true);

  // Clean close
  c1.close();
  c2.close();
  await new Promise((r) => setTimeout(r, 80));
  assert.equal(wss.clients.size, 0);

  wss.close();
  await new Promise((resolve) => server.close(resolve));
});
