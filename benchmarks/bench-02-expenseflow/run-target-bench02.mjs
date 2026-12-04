import { execFileSync, spawn } from 'node:child_process';
import fs from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

/**
 * Stack-agnostic target lifecycle runner for Bench-02: ExpenseFlow (M7).
 * Boots one of the 4 runtime stacks (`java-spring`, `python-fastapi`, `rosetta-jvm`, `rosetta-wasm`),
 * measures cold boot latency to `/health == 200 UP`, executes the external black-box suite
 * (`run-blackbox-bench02.mjs --mode v1|v2`), checks Virtual Thread pinning on JVM targets,
 * and writes `bench-out/blackbox-bench02-<mode>-<target>.json`.
 */

const SUITE_DIR = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(SUITE_DIR, '../..');
const BENCH_OUT_DIR = path.join(REPO_ROOT, 'bench-out');
const WASM_HOST_RUNNER = path.join(REPO_ROOT, 'benchmarks', 'bench-01-terminals', 'suite-m5', 'wasm-host-runner.mjs');

function parseArgs(argv) {
  const opts = { target: 'rosetta-jvm', mode: 'v1', keepLogs: false };
  for (let i = 0; i < argv.length; i += 1) {
    const a = argv[i];
    if (a === '--target' && argv[i + 1]) opts.target = argv[++i];
    else if (a.startsWith('--target=')) opts.target = a.slice('--target='.length);
    else if (a === '--mode' && argv[i + 1]) opts.mode = argv[++i];
    else if (a.startsWith('--mode=')) opts.mode = a.slice('--mode='.length);
    else if (a === '--keep-logs') opts.keepLogs = true;
  }
  return opts;
}

function resolveJavaExecutable() {
  if (process.env.JAVA_HOME) {
    const cand = path.join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java');
    if (fs.existsSync(cand)) return cand;
  }
  return 'java';
}

function resolveTargetSpec(targetName, mode) {
  const javaBin = resolveJavaExecutable();
  if (targetName === 'rosetta-jvm') {
    const jarPath = path.join(BENCH_OUT_DIR, `expenseflow-rosetta-${mode}.jar`);
    const cwd = path.join(REPO_ROOT, 'examples', mode === 'v2' ? 'expenseflow-rosetta-v2' : 'expenseflow-rosetta');
    if (!fs.existsSync(jarPath)) {
      throw new Error(`Rosetta JVM JAR not found at '${jarPath}'.`);
    }
    return {
      name: targetName,
      runtimeKind: 'rosetta-jvm',
      command: javaBin,
      args: ['-Xverify:all', '-Djdk.tracePinnedThreads=full', '-jar', jarPath],
      cwd,
      artifactPath: jarPath
    };
  }
  if (targetName === 'rosetta-wasm') {
    const wasmDir = path.join(BENCH_OUT_DIR, `expenseflow-rosetta-${mode}-wasm`);
    const wasmFile = fs.existsSync(wasmDir) ? fs.readdirSync(wasmDir).find((f) => f.endsWith('.wasm')) : null;
    if (!wasmFile) {
      throw new Error(`Rosetta WASM binary not found in '${wasmDir}'.`);
    }
    const wasmPath = path.join(wasmDir, wasmFile);
    return {
      name: targetName,
      runtimeKind: 'rosetta-wasm',
      command: process.execPath,
      args: [WASM_HOST_RUNNER, '--dir', wasmDir],
      cwd: wasmDir,
      artifactPath: wasmPath
    };
  }
  if (targetName === 'java-spring') {
    const projectDir = path.join(REPO_ROOT, 'benchmarks', 'baseline-java-spring-expenseflow');
    const jarPath = path.join(projectDir, 'build', 'libs', 'baseline-java-spring-expenseflow.jar');
    if (!fs.existsSync(jarPath)) {
      throw new Error(`Java Spring Boot JAR not found at '${jarPath}'.`);
    }
    return {
      name: targetName,
      runtimeKind: 'java-spring',
      command: javaBin,
      args: ['-jar', jarPath],
      cwd: projectDir,
      artifactPath: jarPath
    };
  }
  if (targetName === 'python-fastapi') {
    const projectDir = path.join(REPO_ROOT, 'benchmarks', 'baseline-python-fastapi-expenseflow');
    const pyBin = process.platform === 'win32'
      ? path.join(projectDir, '.venv', 'Scripts', 'python.exe')
      : path.join(projectDir, '.venv', 'bin', 'python');
    if (!fs.existsSync(pyBin)) {
      throw new Error(`Python virtualenv executable not found at '${pyBin}'.`);
    }
    const entryPy = path.join(projectDir, 'app', 'main.py');
    return {
      name: targetName,
      runtimeKind: 'python-fastapi',
      command: pyBin,
      args: ['-m', 'app.main'],
      cwd: projectDir,
      artifactPath: fs.existsSync(entryPy) ? entryPy : pyBin
    };
  }
  throw new Error(`Unknown target '${targetName}'. Expected rosetta-jvm | rosetta-wasm | java-spring | python-fastapi`);
}

function getAvailablePort() {
  return new Promise((resolve, reject) => {
    const srv = net.createServer();
    srv.unref();
    srv.on('error', reject);
    srv.listen(0, '127.0.0.1', () => {
      const addr = srv.address();
      const port = typeof addr === 'object' && addr ? addr.port : null;
      srv.close((err) => (err ? reject(err) : resolve(port)));
    });
  });
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function readLogTail(logPath, maxChars = 3500) {
  if (!fs.existsSync(logPath)) return '';
  const text = fs.readFileSync(logPath, 'utf8');
  return text.length > maxChars ? text.slice(-maxChars) : text;
}

async function waitForHealth(baseUrl, childState, logPath, timeoutMs = 45_000) {
  const t0 = performance.now();
  const deadline = t0 + timeoutMs;
  while (performance.now() < deadline) {
    if (childState.exited) {
      throw new Error(`Target exited prematurely (code=${childState.code}).\n${readLogTail(logPath)}`);
    }
    try {
      const res = await fetch(`${baseUrl}/health`);
      if (res.status === 200) {
        const body = await res.json().catch(() => null);
        if (body?.status === 'UP') {
          return Math.round(performance.now() - t0);
        }
      }
    } catch {
      // waiting for server socket
    }
    await sleep(30);
  }
  throw new Error(`Timed out waiting for ${baseUrl}/health.\n${readLogTail(logPath)}`);
}

function runSuite(mode, extraEnv) {
  return new Promise((resolve, reject) => {
    const child = spawn(process.execPath, [path.join(SUITE_DIR, 'run-blackbox-bench02.mjs'), '--mode', mode], {
      cwd: SUITE_DIR,
      env: { ...process.env, ...extraEnv },
      stdio: 'inherit'
    });
    child.on('error', reject);
    child.on('exit', (code, sig) => resolve(sig ? 1 : (code ?? 1)));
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
  if (await waitExit(2500)) return;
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
  const spec = resolveTargetSpec(opts.target, opts.mode);
  const port = await getAvailablePort();
  const baseUrl = `http://127.0.0.1:${port}`;
  const stamp = new Date().toISOString().replaceAll(/[:.]/g, '-');
  const runDir = path.join(BENCH_OUT_DIR, `run-m7-${opts.mode}-${spec.name}-${stamp}`);
  const dbDir = path.join(runDir, 'db');
  const exportDir = path.join(runDir, 'exports');
  const logPath = path.join(runDir, 'server.log');
  const reportPath = path.join(BENCH_OUT_DIR, `blackbox-bench02-${opts.mode}-${spec.name}.json`);

  fs.mkdirSync(dbDir, { recursive: true });
  fs.mkdirSync(exportDir, { recursive: true });

  const h2Path = path.join(dbDir, 'expenseflow').replaceAll('\\', '/');
  const dbUrl = `jdbc:h2:file:${h2Path};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=TRUE`;
  const sqlitePath = path.join(dbDir, 'expenseflow.sqlite');

  const env = {
    SERVER_PORT: String(port),
    BENCH01_PORT: String(port),
    BENCH01_BASE_URL: baseUrl,
    BENCH01_DB_URL: dbUrl,
    BENCH01_DB_USER: 'sa',
    BENCH01_DB_PASSWORD: '',
    BENCH01_SQLITE_PATH: sqlitePath,
    BENCH01_EXPORT_DIR: exportDir,
    BENCH02_MODE: opts.mode,
    ROSETTA_JWT_SECRET: 'rosetta-expenseflow-m7-jwt-secret-2026-min-32-bytes',
    BENCH01_BLACKBOX_REPORT: reportPath
  };

  console.log(`[runner-bench02] Target=${spec.name} Mode=${opts.mode} Port=${port}`);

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

    const startupMs = await waitForHealth(baseUrl, childState, logPath, 45_000);
    console.log(`[runner-bench02] Healthy in ${startupMs} ms`);

    const exitCode = await runSuite(opts.mode, env);
    passed = exitCode === 0;

    const fullLog = fs.existsSync(logPath) ? fs.readFileSync(logPath, 'utf8') : '';
    const pinnedThreadWarnings = (fullLog.match(/VirtualThread\[[^\]]*\].*pinned/gi) || []).length;
    if (fs.existsSync(reportPath)) {
      const rep = JSON.parse(fs.readFileSync(reportPath, 'utf8'));
      const artifactSize = fs.existsSync(spec.artifactPath) ? fs.statSync(spec.artifactPath).size : 0;
      rep.target = {
        name: spec.name,
        runtimeKind: spec.runtimeKind,
        mode: opts.mode,
        artifactPath: spec.artifactPath,
        artifactSizeBytes: artifactSize,
        startupMs,
        pinnedThreadWarnings
      };
      fs.writeFileSync(reportPath, `${JSON.stringify(rep, null, 2)}\n`, 'utf8');
    }
    if (pinnedThreadWarnings > 0) {
      throw new Error(`Detected ${pinnedThreadWarnings} Virtual Thread pinning warning(s)!`);
    }
    console.log(`[runner-bench02] Completed target=${spec.name} (${opts.mode}) | startupMs=${startupMs} | passed=${passed}`);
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
      console.log(`[runner-bench02] Server log preserved at ${logPath}`);
    }
  }
}

main().catch((err) => {
  console.error(`[runner-bench02] Error: ${err.message}`);
  process.exit(1);
});
