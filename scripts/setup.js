'use strict';

const fs = require('node:fs');
const path = require('node:path');
const readline = require('node:readline');
const { findFfmpeg } = require('../lib/camera');
const { detectProvider, maskKey } = require('../lib/secrets');

const ROOT_DIR = path.join(__dirname, '..');
const ENV_PATH = path.join(ROOT_DIR, '.env');

function askHidden(promptText) {
  return new Promise((resolve) => {
    if (!process.stdin.isTTY) {
      const rl = readline.createInterface({ input: process.stdin, output: process.stdout });
      rl.question(promptText, (ans) => {
        rl.close();
        resolve(ans.trim());
      });
      return;
    }

    process.stdout.write(promptText);
    const stdin = process.stdin;
    const prevRaw = stdin.isRaw;
    stdin.setRawMode(true);
    stdin.resume();
    stdin.setEncoding('utf8');

    let buf = '';
    const onData = (ch) => {
      for (const c of ch) {
        if (c === '\r' || c === '\n') {
          stdin.setRawMode(Boolean(prevRaw));
          stdin.pause();
          stdin.removeListener('data', onData);
          process.stdout.write('\n');
          resolve(buf.trim());
          return;
        }
        if (c === '\u0003') {
          stdin.setRawMode(Boolean(prevRaw));
          process.stdout.write('\n');
          process.exit(1);
        }
        if (c === '\u007f' || c === '\b') {
          if (buf.length > 0) {
            buf = buf.slice(0, -1);
            process.stdout.write('\b \b');
          }
        } else {
          buf += c;
          process.stdout.write('*');
        }
      }
    };
    stdin.on('data', onData);
  });
}

function upsertEnvKey(filePath, envName, value) {
  let content = fs.existsSync(filePath) ? fs.readFileSync(filePath, 'utf8') : '';
  const regex = new RegExp(`^${envName}=.*$`, 'm');
  const line = `${envName}=${value}`;
  if (regex.test(content)) {
    content = content.replace(regex, line);
  } else {
    if (content.length && !content.endsWith('\n')) content += '\n';
    content += `${line}\n`;
  }
  fs.writeFileSync(filePath, content, { mode: 0o600 });
  try {
    fs.chmodSync(filePath, 0o600);
  } catch {
    // Non-POSIX OS
  }
}

async function main() {
  console.log('');
  console.log('  ❄  Snow Window Setup');
  console.log('  ────────────────────');
  console.log(`  Node.js : ${process.version}`);
  const ffmpeg = findFfmpeg();
  console.log(`  ffmpeg  : ${ffmpeg ? ffmpeg : 'not found (run "npm run install-ffmpeg" to connect an RTSP camera)'}`);
  console.log('');
  console.log('  You only need an AI key to generate ONE snowy twin photo of your yard.');
  console.log('  You can also skip this and paste a key once in the browser (RAM-only,');
  console.log('  never saved to disk) or use the free manual drop-in.');
  console.log('');
  console.log('  Free Gemini API key : https://aistudio.google.com/apikey');
  console.log('  OpenAI API key      : https://platform.openai.com/api-keys');
  console.log('');

  const key = await askHidden('  Paste Gemini (AIza...) or OpenAI (sk-...) key (Enter to skip): ');
  if (!key) {
    console.log('\n  Skipped. You can start Snow Window right now with: npm start\n');
    return;
  }

  const provider = detectProvider(key);
  if (!provider) {
    console.error('\n  ✗ Unrecognized key format. Expected a Gemini key (AIza...) or OpenAI key (sk-...).\n');
    process.exit(1);
  }

  const envName = provider === 'openai' ? 'OPENAI_API_KEY' : 'GEMINI_API_KEY';
  upsertEnvKey(ENV_PATH, envName, key);
  console.log(`\n  ✓ Saved ${provider.toUpperCase()} key (${maskKey(key)}) to .env with owner-only permissions (0600).`);
  console.log('  ✓ .env is listed in .gitignore and will never be committed to git.');
  console.log('\n  Start Snow Window with: npm start\n');
}

main().catch((err) => {
  console.error('Setup failed:', err.message);
  process.exit(1);
});
