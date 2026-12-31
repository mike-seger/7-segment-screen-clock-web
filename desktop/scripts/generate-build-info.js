#!/usr/bin/env node
const { execSync } = require('child_process');
const fs = require('fs');
const path = require('path');

const desktopDir = path.join(__dirname, '..');

let gitCommit = 'unknown';
try {
  gitCommit = execSync('git rev-parse --short HEAD', { cwd: desktopDir, timeout: 2000 }).toString().trim() || 'unknown';
} catch (_) {}

const buildTime = new Date().toISOString().replace(/\.\d{3}Z$/, 'Z');
const outFile = path.join(desktopDir, 'build-info.json');
fs.writeFileSync(outFile, JSON.stringify({ buildTime, gitCommit }) + '\n');
console.log(`Generated build-info.json (buildTime=${buildTime}, gitCommit=${gitCommit})`);
