'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const { Mp4FragmentParser, extractAvcCodec, redactRtspUrl, buildRtspUrl, wholeAddress } = require('../lib/camera');

function makeBox(type, payload) {
  const buf = Buffer.alloc(8 + payload.length);
  buf.writeUInt32BE(buf.length, 0);
  buf.write(type, 4, 4, 'ascii');
  payload.copy(buf, 8);
  return buf;
}

test('extractAvcCodec parses avcC profile/compat/level and falls back safely', () => {
  const avccBox = makeBox('avcC', Buffer.from([1, 0x64, 0x00, 0x28, 0xff, 0xe1]));
  const moov = makeBox('moov', avccBox);
  assert.equal(extractAvcCodec(moov), 'avc1.640028');
  assert.equal(extractAvcCodec(makeBox('moov', Buffer.from('empty'))), 'avc1.42e01e');
});

test('Mp4FragmentParser emits init and fragment across arbitrary split chunks', () => {
  const ftyp = makeBox('ftyp', Buffer.from('isom\x00\x00\x02\x00', 'binary'));
  const avcc = makeBox('avcC', Buffer.from([1, 0x64, 0x00, 0x28, 0xff]));
  const moov = makeBox('moov', avcc);
  const moof = makeBox('moof', Buffer.from('mfhd_traf_data'));
  const mdat = makeBox('mdat', Buffer.from('encoded_h264_nal_payload'));

  const stream = Buffer.concat([ftyp, moov, moof, mdat]);
  const parser = new Mp4FragmentParser();
  const inits = [];
  const fragments = [];
  parser.on('init', (evt) => inits.push(evt));
  parser.on('fragment', (frag) => fragments.push(frag));

  // Feed in 3-byte slices to test partial header/box reassembly
  for (let i = 0; i < stream.length; i += 3) {
    parser.push(stream.subarray(i, Math.min(i + 3, stream.length)));
  }

  assert.equal(inits.length, 1);
  assert.equal(inits[0].codec, 'avc1.640028');
  assert.deepEqual(inits[0].data, Buffer.concat([ftyp, moov]));

  assert.equal(fragments.length, 1);
  assert.deepEqual(fragments[0], Buffer.concat([moof, mdat]));
});

test('redactRtspUrl masks RTSP credentials', () => {
  assert.equal(
    redactRtspUrl('rtsp://camuser:SuperSecret123@192.168.1.42:554/stream1'),
    'rtsp://camuser:***@192.168.1.42:554/stream1'
  );
  assert.equal(redactRtspUrl('rtsp://192.168.1.42:554/stream2'), 'rtsp://192.168.1.42:554/stream2');
});

test('the address box takes an address on its own or a whole rtsp:// address', () => {
  assert.equal(wholeAddress({ host: '192.168.1.42' }), '');
  assert.equal(buildRtspUrl({ host: '192.168.1.42', stream: 'stream1' }), 'rtsp://192.168.1.42:554/stream1');
  assert.equal(wholeAddress({ host: '192.168.1.42:8554/yard' }), 'rtsp://192.168.1.42:8554/yard');
  assert.equal(
    wholeAddress({ host: 'rtsp://10.0.0.5/cam?channel=1', username: 'me', password: 'p@ss' }),
    'rtsp://me:p%40ss@10.0.0.5/cam?channel=1'
  );
  assert.equal(wholeAddress({ host: 'rtsp://a:b@10.0.0.5/live', username: 'me', password: 'x' }), 'rtsp://a:b@10.0.0.5/live');
});

test('redactRtspUrl masks passwords carried in the path', () => {
  assert.equal(
    redactRtspUrl('rtsp://10.0.0.5:554/user=me&password=hunter2&channel=1'),
    'rtsp://10.0.0.5:554/user=me&password=***&channel=1'
  );
});
