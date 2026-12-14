const fs = require('fs');
const { spawn } = require('child_process');

const jar = 'd:\\IDEA\\workplace\\safeledger\\bank-mcp-server\\target\\bank-mcp-server-0.1.0-SNAPSHOT.jar';
const log = fs.createWriteStream('d:\\IDEA\\workplace\\safeledger\\mcp.log', { flags: 'a' });
const err = fs.createWriteStream('d:\\IDEA\\workplace\\safeledger\\mcp-err.log', { flags: 'a' });
const out = fs.createWriteStream('d:\\IDEA\\workplace\\safeledger\\mcp-out.log', { flags: 'a' });

const env = { ...process.env, IDENTITY_HMAC_SECRET: process.env.IDENTITY_HMAC_SECRET || 'REMOVED_SET_YOUR_OWN', BANK_API_URL: 'http://localhost:8081' };
const child = spawn('java', ['-jar', jar], { env, detached: true });
child.stdout.pipe(out);
child.stderr.pipe(err);
child.unref();
console.log('MCP server PID:', child.pid);
