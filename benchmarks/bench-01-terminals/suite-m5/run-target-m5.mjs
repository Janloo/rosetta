import { execFileSync, spawn } from 'node:child_process';
import fs from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const SUITE_DIR = path.dirname(fileURLToPath(import.meta.url));
const TERMINALS_ROOT = path.resolve(SUITE_DIR, '..');
const REPO_ROOT = path.resolve(TERMINALS_ROOT, '../..');
const BENCH_OUT_DIR = path.join(REPO_ROOT, 'bench-out');

function parseArgs(argv) {
  const opts = { target: 'realworld-rosetta-m5', keepLogs: false };
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === '--target' && argv[i + 1]) {
      opts.target = argv[i + 1];
      i += 1;
    } else if (arg.startsWith('--target=')) {
      opts.target = arg.slice('--target='.length);
    } else if (arg === '--keep-logs') {
      opts.keepLogs = true;
    }
  }
  return opts;
}

function resolveJavaExecutable() {
  if (process.env.JAVA_HOME) {
    const candidate = path.join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java');
    if (fs.existsSync(candidate)) {
      return candidate;
    }
  }
  return 'java';
}

function resolveTargetSpec(targetName) {
  const javaBin = resolveJavaExecutable();
  if (targetName === 'realworld-rosetta-m5') {
    const jarPath = path.join(BENCH_OUT_DIR, 'realworld-rosetta-m5.jar');
    if (!fs.existsSync(jarPath)) {
      throw new Error(`Rosetta M5 RealWorld JAR not found at '${jarPath}'. Run ':compiler:test' first.`);
    }
    return {
      name: targetName,
      runtimeKind: 'jvm',
      command: javaBin,
      args: ['-Xverify:all', '-Djdk.tracePinnedThreads=full', '-jar', jarPath],
      cwd: path.join(REPO_ROOT, 'examples', 'realworld-rosetta-m5'),
      artifactPath: jarPath
    };
  }
  if (targetName === 'realworld-rosetta-m6') {
    const jarPath = path.join(BENCH_OUT_DIR, 'realworld-rosetta-m6.jar');
    if (!fs.existsSync(jarPath)) {
      throw new Error(`Rosetta M6 RealWorld JAR not found at '${jarPath}'. Run ':compiler:test' first.`);
    }
    return {
      name: targetName,
      runtimeKind: 'jvm',
      command: javaBin,
      args: ['-Xverify:all', '-Djdk.tracePinnedThreads=full', '-jar', jarPath],
      cwd: path.join(REPO_ROOT, 'examples', 'realworld-rosetta-m6'),
      artifactPath: jarPath
    };
  }
  if (targetName === 'realworld-rosetta-m6-wasm' || targetName === 'realworld-rosetta-m5-wasm') {
    const wasmDir = path.join(BENCH_OUT_DIR, targetName);
    const wasmFile = fs.existsSync(wasmDir) ? fs.readdirSync(wasmDir).find((f) => f.endsWith('.wasm')) : null;
    if (!wasmFile) {
      throw new Error(`Rosetta WASM target directory/binary not found at '${wasmDir}'. Run ':compiler:test' first.`);
    }
    const wasmPath = path.join(wasmDir, wasmFile);
    return {
      name: targetName,
      runtimeKind: 'wasm',
      command: process.execPath,
      args: [path.join(SUITE_DIR, 'wasm-host-runner.mjs'), '--dir', wasmDir],
      cwd: wasmDir,
      artifactPath: wasmPath
    };
  }
  if (targetName === 'baseline-java-spring-realworld-m5') {
    const projectDir = path.join(REPO_ROOT, 'benchmarks', 'baseline-java-spring-realworld-m5');
    const jarPath = path.join(projectDir, 'build', 'libs', 'baseline-java-spring-realworld-m5.jar');
    if (!fs.existsSync(jarPath)) {
      throw new Error(`Spring Boot M5 RealWorld JAR not found at '${jarPath}'. Run 'gradlew bootJar' first.`);
    }
    return {
      name: targetName,
      runtimeKind: 'jvm',
      command: javaBin,
      args: ['-jar', jarPath],
      cwd: projectDir,
      artifactPath: jarPath
    };
  }
  throw new Error(`Unknown target '${targetName}'. Supported: realworld-rosetta-m5, realworld-rosetta-m6, realworld-rosetta-m6-wasm, realworld-rosetta-m5-wasm, baseline-java-spring-realworld-m5`);
}

function getAvailablePort() {
  return new Promise((resolve, reject) => {
    const server = net.createServer();
    server.unref();
    server.on('error', reject);
    server.listen(0, '127.0.0.1', () => {
      const address = server.address();
      const port = typeof address === 'object' && address ? address.port : null;
      server.close((err) => (err ? reject(err) : resolve(port)));
    });
  });
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function readLogTail(logPath, maxChars = 3000) {
  if (!fs.existsSync(logPath)) return '';
  const text = fs.readFileSync(logPath, 'utf8');
  return text.length > maxChars ? text.slice(-maxChars) : text;
}

async function waitForHealth(baseUrl, childState, logPath, timeoutMs = 40_000) {
  const startedAt = performance.now();
  const deadline = startedAt + timeoutMs;
  while (performance.now() < deadline) {
    if (childState.exited) {
      throw new Error(
        `Target exited prematurely (code=${childState.code}, signal=${childState.signal}).\n${readLogTail(logPath)}`
      );
    }
    try {
      const res = await fetch(`${baseUrl}/health`);
      if (res.status === 200) {
        const body = await res.json().catch(() => null);
        if (body?.status === 'UP') {
          return Math.round(performance.now() - startedAt);
        }
      }
    } catch {
      // booting
    }
    await sleep(50);
  }
  throw new Error(`Timed out waiting for ${baseUrl}/health.\n${readLogTail(logPath)}`);
}

function runNodeScript(scriptPath, extraEnv) {
  return new Promise((resolve, reject) => {
    const child = spawn(process.execPath, [scriptPath], {
      cwd: TERMINALS_ROOT,
      env: { ...process.env, ...extraEnv },
      stdio: 'inherit'
    });
    child.on('error', reject);
    child.on('exit', (code, signal) => resolve(signal ? 1 : (code ?? 1)));
  });
}

async function terminateProcess(child, childState) {
  if (!child || childState.exited) return;
  const waitExit = (ms) => new Promise((resolve) => {
    if (childState.exited) return resolve(true);
    const t = setTimeout(() => { child.off('exit', onExit); resolve(false); }, ms);
    function onExit() { clearTimeout(t); resolve(true); }
    child.once('exit', onExit);
  });
  try { child.kill('SIGTERM'); } catch {}
  if (await waitExit(3000)) return;
  if (process.platform === 'win32' && child.pid) {
    try { execFileSync('taskkill', ['/PID', String(child.pid), '/T', '/F'], { stdio: 'ignore' }); } catch {}
  } else {
    try { child.kill('SIGKILL'); } catch {}
  }
  await waitExit(2000);
}

async function removeDirWithRetry(dirPath) {
  for (let i = 1; i <= 4; i += 1) {
    if (!fs.existsSync(dirPath)) return;
    try { fs.rmSync(dirPath, { recursive: true, force: true }); return; } catch { await sleep(150 * i); }
  }
}

async function main() {
  const opts = parseArgs(process.argv.slice(2));
  const spec = resolveTargetSpec(opts.target);
  const port = await getAvailablePort();
  const baseUrl = `http://127.0.0.1:${port}`;
  const stamp = new Date().toISOString().replaceAll(/[:.]/g, '-');
  const runDir = path.join(BENCH_OUT_DIR, `run-m5-${spec.name}-${stamp}`);
  const dbDir = path.join(runDir, 'db');
  const exportDir = path.join(runDir, 'exports');
  const logPath = path.join(runDir, 'server.log');
  const reportPath = path.join(BENCH_OUT_DIR, `blackbox-${spec.name}.json`);

  fs.mkdirSync(dbDir, { recursive: true });
  fs.mkdirSync(exportDir, { recursive: true });

  const h2Path = path.join(dbDir, 'realworld').replaceAll('\\', '/');
  const dbUrl = `jdbc:h2:file:${h2Path};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=TRUE`;
  const sqlitePath = path.join(dbDir, 'realworld.sqlite');

  const env = {
    SERVER_PORT: String(port),
    BENCH01_PORT: String(port),
    BENCH01_BASE_URL: baseUrl,
    BENCH01_DB_URL: dbUrl,
    BENCH01_DB_USER: 'sa',
    BENCH01_DB_PASSWORD: '',
    BENCH01_SQLITE_PATH: sqlitePath,
    BENCH01_EXPORT_DIR: exportDir,
    ROSETTA_JWT_SECRET: 'rosetta-realworld-m5-terminal-verification-secret-2026',
    BENCH01_BLACKBOX_REPORT: reportPath
  };

  console.log(`[runner-m5] Target=${spec.name} (${spec.artifactPath})`);
  console.log(`[runner-m5] Port=${port} Runtime=${spec.runtimeKind}`);

  const logFd = fs.openSync(logPath, 'a');
  const childState = { exited: false, code: null, signal: null };
  let child = null;
  let passed = false;

  try {
    child = spawn(spec.command, spec.args, {
      cwd: spec.cwd,
      env: { ...process.env, ...env },
      stdio: ['ignore', logFd, logFd]
    });
    child.on('exit', (code, signal) => {
      childState.exited = true;
      childState.code = code;
      childState.signal = signal;
    });

    const startupMs = await waitForHealth(baseUrl, childState, logPath, 40_000);
    console.log(`[runner-m5] Healthy in ${startupMs} ms`);

    const exitCode = await runNodeScript(path.join(SUITE_DIR, 'run-blackbox-m5.mjs'), env);
    passed = exitCode === 0;

    const fullLog = fs.existsSync(logPath) ? fs.readFileSync(logPath, 'utf8') : '';
    const pinnedThreadWarnings = (fullLog.match(/VirtualThread\[[^\]]*\].*pinned/gi) || []).length;
    if (fs.existsSync(reportPath)) {
      const rep = JSON.parse(fs.readFileSync(reportPath, 'utf8'));
      const artifactSize = fs.statSync(spec.artifactPath).size;
      rep.target = {
        name: spec.name,
        runtimeKind: spec.runtimeKind,
        artifactPath: spec.artifactPath,
        jarSizeBytes: artifactSize,
        artifactSizeBytes: artifactSize,
        startupMs,
        pinnedThreadWarnings
      };
      fs.writeFileSync(reportPath, `${JSON.stringify(rep, null, 2)}\n`, 'utf8');
    }
    if (pinnedThreadWarnings > 0) {
      throw new Error(`Detected ${pinnedThreadWarnings} Virtual Thread pinning warning(s) in server log!`);
    }
    console.log(`[runner-m5] Completed target=${spec.name} | startupMs=${startupMs} | pinnedThreads=${pinnedThreadWarnings} | report=${reportPath}`);
    if (!passed) process.exitCode = 1;
  } finally {
    await terminateProcess(child, childState);
    try { fs.closeSync(logFd); } catch {}
    await sleep(250);
    await removeDirWithRetry(dbDir);
    await removeDirWithRetry(exportDir);
    if (!opts.keepLogs && passed) {
      await removeDirWithRetry(runDir);
    } else if (fs.existsSync(logPath)) {
      console.log(`[runner-m5] Server log preserved at ${logPath}`);
    }
  }
}

main().catch((err) => {
  console.error(`[runner-m5] Error: ${err.message}`);
  process.exit(1);
});
