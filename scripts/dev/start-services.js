const fs = require('fs');
const path = require('path');
const { spawn } = require('child_process');

// Load local overrides from .env.local (gitignored) so real secrets never hit the repo.
const localEnvPath = path.join(__dirname, '.env.local');
if (fs.existsSync(localEnvPath)) {
  const raw = fs.readFileSync(localEnvPath, 'utf-8');
  for (const line of raw.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith('#')) continue;
    const eq = trimmed.indexOf('=');
    if (eq > 0) process.env[trimmed.substring(0, eq).trim()] = trimmed.substring(eq + 1).trim();
  }
}

const JAVA = 'D:\\jdk\\bin\\java.exe';
const BASE = __dirname;

const services = [
  {
    name: 'bank-api', port: 8081,
    jar: `${BASE}\\mock-bank-api\\target\\mock-bank-api-0.1.0-SNAPSHOT.jar`,
    env: {
      JAVA_HOME: 'D:\\jdk',
      BANK_DB_URL: 'jdbc:postgresql://127.0.0.1:5432/safeledger_bank',
      BANK_DB_USERNAME: 'postgres',
      BANK_DB_PASSWORD: process.env.MCP_DB_PASSWORD || 'REMOVED_SET_YOUR_OWN'
    }
  },
  {
    name: 'mcp', port: 8082,
    jar: `${BASE}\\bank-mcp-server\\target\\bank-mcp-server-0.1.0-SNAPSHOT.jar`,
    env: {
      JAVA_HOME: 'D:\\jdk',
      MCP_DB_URL: 'jdbc:postgresql://127.0.0.1:5432/safeledger_mcp',
      MCP_DB_USERNAME: 'postgres',
      MCP_DB_PASSWORD: process.env.MCP_DB_PASSWORD || 'REMOVED_SET_YOUR_OWN',
      BANK_API_URL: 'http://localhost:8081',
      IDENTITY_HMAC_SECRET: process.env.IDENTITY_HMAC_SECRET || 'REMOVED_SET_YOUR_OWN'
    }
  },
  {
    name: 'agent', port: 8080,
    jar: `${BASE}\\agent-service\\target\\agent-service-0.1.0-SNAPSHOT.jar`,
    env: {
      JAVA_HOME: 'D:\\jdk',
      MCP_SERVER_URL: 'http://localhost:8082',
      IDENTITY_HMAC_SECRET: process.env.IDENTITY_HMAC_SECRET || 'REMOVED_SET_YOUR_OWN',
      SAFELEDGER_CHAT_MODEL: 'deepseek',
      DEEPSEEK_API_KEY: process.env.DEEPSEEK_API_KEY || 'REMOVED_SET_YOUR_OWN',
      DEEPSEEK_MODEL: 'deepseek-chat',
      BEDROCK_GUARDRAIL_ENABLED: 'false'
    }
  }
];

const procs = [];
for (const s of services) {
  const logF = fs.openSync(`${BASE}\\${s.name}.log`, 'w');
  const p = spawn(JAVA, ['-jar', s.jar], {
    cwd: BASE,
    env: { ...process.env, ...s.env },
    stdio: ['ignore', logF, logF],
    detached: true
  });
  p.unref();
  procs.push({ ...s, pid: p.pid });
  console.log(`[START] ${s.name} pid=${p.pid} port=${s.port}`);
}

console.log('\nAll launched. Waiting forever (Ctrl+C to kill)...');

// Keep alive
setInterval(() => {}, 1 << 30);
