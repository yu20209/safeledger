const { spawn } = require('child_process');
const fs = require('fs');

const JAVA = 'D:\\jdk\\bin\\java.exe';
const BASE = 'd:\\IDEA\\workplace\\safeledger';
const jar = `${BASE}\\agent-service\\target\\agent-service-0.1.0-SNAPSHOT.jar`;

const env = {
  ...process.env,
  JAVA_HOME: 'D:\\jdk',
  MCP_SERVER_URL: 'http://localhost:8082',
  IDENTITY_HMAC_SECRET: 'REMOVED_HMAC_SECRET',
  SAFELEDGER_CHAT_MODEL: 'deepseek',
  DEEPSEEK_API_KEY: 'REMOVED_DEEPSEEK_API_KEY',
  DEEPSEEK_MODEL: 'deepseek-chat',
  BEDROCK_GUARDRAIL_ENABLED: 'false'
};

const logF = fs.openSync(`${BASE}\\agent.log`, 'w');
const p = spawn(JAVA, ['-jar', jar], { cwd: BASE, env, stdio: ['ignore', logF, logF], detached: true });
p.unref();
console.log(`[START] agent-service pid=${p.pid} port=8080`);
setInterval(() => {}, 1 << 30);
