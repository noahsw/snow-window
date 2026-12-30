'use strict';

const dgram = require('node:dgram');
const os = require('node:os');

function isPrivateIpv4(ip) {
  return (
    ip.startsWith('192.168.') ||
    ip.startsWith('10.') ||
    /^172\.(1[6-9]|2\d|3[0-1])\./.test(ip)
  );
}

function getLanAddresses() {
  const ifaces = os.networkInterfaces();
  const preferred = [];
  const other = [];

  for (const [name, addrs] of Object.entries(ifaces)) {
    if (!addrs) continue;
    for (const addr of addrs) {
      if (addr.family !== 'IPv4' || addr.internal) continue;
      if (/docker|br-|veth|vmnet|vbox|lo/i.test(name)) continue;
      if (isPrivateIpv4(addr.address)) {
        preferred.push(addr.address);
      } else {
        other.push(addr.address);
      }
    }
  }

  return [...new Set([...preferred, ...other])];
}

function parseSsdpHeaders(raw) {
  const lines = raw.split(/\r?\n/);
  const headers = {};
  for (let i = 1; i < lines.length; i++) {
    const idx = lines[i].indexOf(':');
    if (idx === -1) continue;
    const k = lines[i].slice(0, idx).trim().toLowerCase();
    const v = lines[i].slice(idx + 1).trim();
    headers[k] = v;
  }
  return headers;
}

function classifyDevice(headers) {
  const blob = `${headers.st || ''} ${headers.usn || ''} ${headers.server || ''} ${headers.location || ''}`.toLowerCase();
  if (blob.includes('sony') || blob.includes('bravia') || blob.includes('scalarwebapi')) {
    return { kind: 'sony-bravia', name: 'Sony Bravia TV' };
  }
  if (blob.includes('chromecast') || blob.includes('google') || blob.includes('eureka')) {
    return { kind: 'chromecast', name: 'Google Cast / Android TV' };
  }
  if (blob.includes('dial-multiscreen')) {
    return { kind: 'dial-tv', name: 'Smart TV (DIAL / Cast)' };
  }
  if (blob.includes('mediarenderer')) {
    return { kind: 'dlna', name: 'Smart TV / Media Renderer' };
  }
  return null;
}

function discoverTvDevices(timeoutMs = 2200) {
  return new Promise((resolve) => {
    let socket;
    const found = new Map();
    let settled = false;

    const finish = () => {
      if (settled) return;
      settled = true;
      try {
        if (socket) socket.close();
      } catch {
        // Ignore close errors
      }
      resolve([...found.values()]);
    };

    try {
      socket = dgram.createSocket({ type: 'udp4', reuseAddr: true });
    } catch {
      resolve([]);
      return;
    }

    socket.on('error', () => {
      finish();
    });

    socket.on('message', (msg, rinfo) => {
      const headers = parseSsdpHeaders(msg.toString('utf8'));
      const info = classifyDevice(headers);
      if (!info) return;
      const ip = rinfo.address;
      const existing = found.get(ip);
      // Prefer Sony Bravia classification if a device replies to multiple ST queries
      if (existing && existing.kind === 'sony-bravia' && info.kind !== 'sony-bravia') {
        return;
      }
      found.set(ip, {
        name: info.name,
        ip,
        kind: info.kind,
        location: headers.location || '',
        server: headers.server || '',
      });
    });

    try {
      socket.bind(0, () => {
        const targets = [
          'urn:schemas-sony-com:service:ScalarWebAPI:1',
          'urn:dial-multiscreen-org:service:dial:1',
          'urn:schemas-upnp-org:device:MediaRenderer:1',
        ];
        for (const st of targets) {
          const packet = Buffer.from(
            [
              'M-SEARCH * HTTP/1.1',
              'HOST: 239.255.255.250:1900',
              'MAN: "ssdp:discover"',
              'MX: 1',
              `ST: ${st}`,
              '',
              '',
            ].join('\r\n'),
            'utf8'
          );
          try {
            socket.send(packet, 0, packet.length, 1900, '239.255.255.250');
          } catch {
            // Network/sandbox may block multicast
          }
        }
      });
    } catch {
      finish();
      return;
    }

    const timer = setTimeout(finish, timeoutMs);
    if (timer.unref) timer.unref();
  });
}

module.exports = { getLanAddresses, discoverTvDevices, parseSsdpHeaders };
