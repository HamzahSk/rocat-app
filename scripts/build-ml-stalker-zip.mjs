#!/usr/bin/env node
// Bangun scripts/ml-stalker.zip dari scripts/ml-stalker/ tanpa dependensi
// eksternal: zip writer sendiri (zlib deflateRaw + CRC32).
// Manifest di root ZIP; README disertakan, test/ dikecualikan.
// Tanggal entri tetap agar ZIP reproduksibel antar-build.
import { deflateRawSync } from 'node:zlib';
import { readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { dirname, join, relative, sep } from 'node:path';
import { fileURLToPath } from 'node:url';

const scriptsDir = dirname(fileURLToPath(import.meta.url));
const sourceDir = join(scriptsDir, 'ml-stalker');
const outPath = join(scriptsDir, 'ml-stalker.zip');
const EXCLUDED_DIRS = new Set(['test']);

// CRC32 (IEEE) dengan tabel.
const CRC_TABLE = (() => {
  const table = new Int32Array(256);
  for (let n = 0; n < 256; n++) {
    let c = n;
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    table[n] = c;
  }
  return table;
})();
function crc32(buffer) {
  let crc = 0xffffffff;
  for (let i = 0; i < buffer.length; i++) {
    crc = CRC_TABLE[(crc ^ buffer[i]) & 0xff] ^ (crc >>> 8);
  }
  return (crc ^ 0xffffffff) >>> 0;
}

function collectFiles(dir) {
  const files = [];
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    if (entry.isDirectory()) {
      if (!EXCLUDED_DIRS.has(entry.name)) files.push(...collectFiles(join(dir, entry.name)));
    } else if (entry.isFile()) {
      files.push(join(dir, entry.name));
    }
  }
  return files;
}

// Tanggal DOS tetap: 2027-01-02 00:00:00 (reproduksibel).
const DOS_TIME = 0;
const DOS_DATE = ((2027 - 1980) << 9) | (1 << 5) | 2;

const files = collectFiles(sourceDir)
  .map((path) => ({ path, name: relative(sourceDir, path).split(sep).join('/') }))
  .sort((a, b) => a.name.localeCompare(b.name));

if (!files.some((f) => f.name === 'manifest.json')) {
  throw new Error('manifest.json tidak ditemukan di ' + sourceDir);
}

const localParts = [];
const centralParts = [];
let offset = 0;

for (const file of files) {
  const data = readFileSync(file.path);
  const compressed = deflateRawSync(data, { level: 9 });
  const useStored = compressed.length >= data.length;
  const payload = useStored ? data : compressed;
  const method = useStored ? 0 : 8;
  const crc = crc32(data);
  const nameBuffer = Buffer.from(file.name, 'utf8');

  const local = Buffer.alloc(30);
  local.writeUInt32LE(0x04034b50, 0); // local file header
  local.writeUInt16LE(20, 4); // version needed
  local.writeUInt16LE(0x0800, 6); // flag: nama UTF-8
  local.writeUInt16LE(method, 8);
  local.writeUInt16LE(DOS_TIME, 10);
  local.writeUInt16LE(DOS_DATE, 12);
  local.writeUInt32LE(crc, 14);
  local.writeUInt32LE(payload.length, 18);
  local.writeUInt32LE(data.length, 22);
  local.writeUInt16LE(nameBuffer.length, 26);
  local.writeUInt16LE(0, 28); // extra length
  localParts.push(local, nameBuffer, payload);

  const central = Buffer.alloc(46);
  central.writeUInt32LE(0x02014b50, 0); // central directory header
  central.writeUInt16LE(20, 4); // version made by
  central.writeUInt16LE(20, 6); // version needed
  central.writeUInt16LE(0x0800, 8);
  central.writeUInt16LE(method, 10);
  central.writeUInt16LE(DOS_TIME, 12);
  central.writeUInt16LE(DOS_DATE, 14);
  central.writeUInt32LE(crc, 16);
  central.writeUInt32LE(payload.length, 20);
  central.writeUInt32LE(data.length, 24);
  central.writeUInt16LE(nameBuffer.length, 28);
  central.writeUInt16LE(0, 30); // extra
  central.writeUInt16LE(0, 32); // comment
  central.writeUInt16LE(0, 34); // disk number
  central.writeUInt16LE(0, 36); // internal attrs
  central.writeUInt32LE(0, 38); // external attrs
  central.writeUInt32LE(offset, 42);
  centralParts.push(central, nameBuffer);

  offset += local.length + nameBuffer.length + payload.length;
}

const centralSize = centralParts.reduce((sum, part) => sum + part.length, 0);
const end = Buffer.alloc(22);
end.writeUInt32LE(0x06054b50, 0); // end of central directory
end.writeUInt16LE(0, 4);
end.writeUInt16LE(0, 6);
end.writeUInt16LE(files.length, 8);
end.writeUInt16LE(files.length, 10);
end.writeUInt32LE(centralSize, 12);
end.writeUInt32LE(offset, 16);
end.writeUInt16LE(0, 20); // comment length

const zip = Buffer.concat([...localParts, ...centralParts, end]);
writeFileSync(outPath, zip);

console.log('ml-stalker.zip: ' + zip.length + ' byte, ' + files.length + ' berkas');
for (const file of files) {
  console.log('  ' + file.name + ' (' + statSync(file.path).size + ' byte)');
}
