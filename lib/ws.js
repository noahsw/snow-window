'use strict';

const crypto = require('node:crypto');
const EventEmitter = require('node:events');

const WS_GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11';
const MAX_FRAME_BYTES = 16 * 1024 * 1024; // 16 MB safety cap
const VIDEO_BACKPRESSURE_LIMIT = 262144; // 256 KB

function encodeFrame(opcode, payload) {
  const data = Buffer.isBuffer(payload) ? payload : Buffer.from(payload);
  const len = data.length;
  let header;

  if (len < 126) {
    header = Buffer.allocUnsafe(2);
    header[0] = 0x80 | (opcode & 0x0f);
    header[1] = len;
  } else if (len < 65536) {
    header = Buffer.allocUnsafe(4);
    header[0] = 0x80 | (opcode & 0x0f);
    header[1] = 126;
    header.writeUInt16BE(len, 2);
  } else {
    header = Buffer.allocUnsafe(10);
    header[0] = 0x80 | (opcode & 0x0f);
    header[1] = 127;
    header.writeBigUInt64BE(BigInt(len), 2);
  }

  return Buffer.concat([header, data]);
}

class WebSocketClient extends EventEmitter {
  constructor(socket, request) {
    super();
    this.socket = socket;
    this.request = request;
    this.isAlive = true;
    this.closed = false;
    this._buffer = Buffer.alloc(0);
    this._fragOpcode = null;
    this._fragChunks = [];
    this._fragSize = 0;

    socket.setNoDelay(true);
    socket.on('data', (chunk) => this._onData(chunk));
    socket.on('close', () => this._handleClose());
    socket.on('end', () => this._handleClose());
    socket.on('error', () => this._handleClose());
  }

  get readyState() {
    return this.closed || this.socket.destroyed ? 3 : 1;
  }

  sendText(text) {
    if (this.closed || this.socket.destroyed) return false;
    try {
      this.socket.write(encodeFrame(0x01, Buffer.from(String(text), 'utf8')));
      return true;
    } catch {
      this._handleClose();
      return false;
    }
  }

  sendJson(obj) {
    return this.sendText(JSON.stringify(obj));
  }

  sendBinary(buf, { dropIfBackpressured = false } = {}) {
    if (this.closed || this.socket.destroyed) return false;
    if (dropIfBackpressured && this.socket.writableLength > VIDEO_BACKPRESSURE_LIMIT) {
      return false;
    }
    try {
      this.socket.write(encodeFrame(0x02, buf));
      return true;
    } catch {
      this._handleClose();
      return false;
    }
  }

  ping() {
    if (this.closed || this.socket.destroyed) return;
    try {
      this.socket.write(encodeFrame(0x09, Buffer.alloc(0)));
    } catch {
      this._handleClose();
    }
  }

  close(code = 1000) {
    if (this.closed) return;
    this.closed = true;
    if (!this.socket.destroyed) {
      try {
        const body = Buffer.allocUnsafe(2);
        body.writeUInt16BE(code, 0);
        this.socket.end(encodeFrame(0x08, body));
      } catch {
        this.socket.destroy();
      }
    }
    this.emit('close');
  }

  terminate() {
    if (this.closed) return;
    this.closed = true;
    if (!this.socket.destroyed) this.socket.destroy();
    this.emit('close');
  }

  _handleClose() {
    if (this.closed) return;
    this.closed = true;
    this.emit('close');
  }

  _onData(chunk) {
    this._buffer = this._buffer.length ? Buffer.concat([this._buffer, chunk]) : chunk;

    while (this._buffer.length >= 2) {
      const b0 = this._buffer[0];
      const b1 = this._buffer[1];
      const fin = (b0 & 0x80) !== 0;
      const opcode = b0 & 0x0f;
      const masked = (b1 & 0x80) !== 0;
      let payloadLen = b1 & 0x7f;
      let offset = 2;

      if (payloadLen === 126) {
        if (this._buffer.length < 4) return;
        payloadLen = this._buffer.readUInt16BE(2);
        offset = 4;
      } else if (payloadLen === 127) {
        if (this._buffer.length < 10) return;
        const bigLen = this._buffer.readBigUInt64BE(2);
        if (bigLen > BigInt(MAX_FRAME_BYTES)) {
          this.close(1009);
          return;
        }
        payloadLen = Number(bigLen);
        offset = 10;
      }

      if (payloadLen > MAX_FRAME_BYTES) {
        this.close(1009);
        return;
      }

      const maskLen = masked ? 4 : 0;
      const totalLen = offset + maskLen + payloadLen;
      if (this._buffer.length < totalLen) return;

      let maskKey = null;
      if (masked) {
        maskKey = this._buffer.subarray(offset, offset + 4);
        offset += 4;
      }

      const rawPayload = this._buffer.subarray(offset, offset + payloadLen);
      const payload = Buffer.from(rawPayload);
      this._buffer = this._buffer.subarray(totalLen);

      if (masked && maskKey) {
        for (let i = 0; i < payload.length; i++) {
          payload[i] ^= maskKey[i & 3];
        }
      }

      this.isAlive = true;

      if (opcode === 0x08) {
        this.close(1000);
        return;
      }
      if (opcode === 0x09) {
        if (!this.closed && !this.socket.destroyed) {
          this.socket.write(encodeFrame(0x0a, payload));
        }
        continue;
      }
      if (opcode === 0x0a) {
        continue;
      }

      if (opcode === 0x00) {
        if (this._fragOpcode === null) continue;
        this._fragSize += payload.length;
        if (this._fragSize > MAX_FRAME_BYTES) {
          this.close(1009);
          return;
        }
        this._fragChunks.push(payload);
        if (fin) {
          const full = Buffer.concat(this._fragChunks);
          const finalOpcode = this._fragOpcode;
          this._fragOpcode = null;
          this._fragChunks = [];
          this._fragSize = 0;
          this._dispatch(finalOpcode, full);
        }
      } else if (opcode === 0x01 || opcode === 0x02) {
        if (fin) {
          this._dispatch(opcode, payload);
        } else {
          this._fragOpcode = opcode;
          this._fragChunks = [payload];
          this._fragSize = payload.length;
        }
      }
    }
  }

  _dispatch(opcode, payload) {
    if (opcode === 0x01) {
      this.emit('message', payload.toString('utf8'), false);
    } else if (opcode === 0x02) {
      this.emit('message', payload, true);
    }
  }
}

class WebSocketServer extends EventEmitter {
  constructor({ server, path = '/ws', heartbeatMs = 30000 }) {
    super();
    this.path = path;
    this.clients = new Set();
    this._onUpgrade = (req, socket, head) => this._handleUpgrade(req, socket, head);
    server.on('upgrade', this._onUpgrade);

    this._heartbeat = setInterval(() => {
      for (const client of this.clients) {
        if (!client.isAlive) {
          client.terminate();
          this.clients.delete(client);
          continue;
        }
        client.isAlive = false;
        client.ping();
      }
    }, heartbeatMs);
    if (this._heartbeat.unref) this._heartbeat.unref();
  }

  _handleUpgrade(req, socket) {
    let urlPath = '/';
    try {
      urlPath = new URL(req.url || '/', 'http://localhost').pathname;
    } catch {
      socket.destroy();
      return;
    }
    if (urlPath !== this.path) {
      return;
    }

    const upgrade = String(req.headers.upgrade || '').toLowerCase();
    const key = req.headers['sec-websocket-key'];
    if (upgrade !== 'websocket' || !key) {
      socket.write('HTTP/1.1 400 Bad Request\r\n\r\n');
      socket.destroy();
      return;
    }

    const accept = crypto
      .createHash('sha1')
      .update(key + WS_GUID)
      .digest('base64');

    const headers = [
      'HTTP/1.1 101 Switching Protocols',
      'Upgrade: websocket',
      'Connection: Upgrade',
      `Sec-WebSocket-Accept: ${accept}`,
      '\r\n',
    ];
    socket.write(headers.join('\r\n'));

    const client = new WebSocketClient(socket, req);
    this.clients.add(client);
    client.on('close', () => {
      this.clients.delete(client);
    });
    this.emit('connection', client, req);
  }

  broadcastJson(obj) {
    const encoded = encodeFrame(0x01, Buffer.from(JSON.stringify(obj), 'utf8'));
    for (const client of this.clients) {
      if (client.closed || client.socket.destroyed) {
        this.clients.delete(client);
        continue;
      }
      try {
        client.socket.write(encoded);
      } catch {
        client.terminate();
        this.clients.delete(client);
      }
    }
  }

  broadcastBinary(buf) {
    const encoded = encodeFrame(0x02, buf);
    for (const client of this.clients) {
      if (client.closed || client.socket.destroyed) {
        this.clients.delete(client);
        continue;
      }
      // Drop stale video frames on slow TV/Wi-Fi links so latency stays near zero.
      if (client.socket.writableLength > VIDEO_BACKPRESSURE_LIMIT) {
        continue;
      }
      try {
        client.socket.write(encoded);
      } catch {
        client.terminate();
        this.clients.delete(client);
      }
    }
  }

  close() {
    clearInterval(this._heartbeat);
    for (const client of this.clients) {
      client.close(1001);
    }
    this.clients.clear();
  }
}

module.exports = { WebSocketServer, WebSocketClient, encodeFrame };
