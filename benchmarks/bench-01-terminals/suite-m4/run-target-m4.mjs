import { execFileSync, spawn } from 'node:child_process';
import fs from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { resolveJdbcDriverJar } from '../suite/db-verifier.mjs';

const SUITE_M4_DIR = path.dirname(fileURLToPath(import.meta.url));
const TERMINALS_ROOT = path.resolve(SUITE_M4_DIR, '..');
const REPO_ROOT = path.resolve(TERMINALS_ROOT, '../..');
const BENCH_OUT_DIR = path.join(REPO_ROOT, 'bench-out');

function parseArgs(argv) {
  const opts = {
    target: 'baseline-java-spring-m4',
    keepLogs: false
  };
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
    const candidate = path.join(
      process.env.JAVA_HOME,
      'bin',
      process.platform === 'win32' ? 'java.exe' : 'java'
    );
    if (fs.existsSync(candidate)) {
      return candidate;
    }
  }
  return 'java';
}

function findRunnableJar(libsDir, preferredName) {
  const preferredPath = path.join(libsDir, preferredName);
  if (fs.existsSync(preferredPath)) {
    return preferredPath;
  }
  if (!fs.existsSync(libsDir)) {
    return null;
  }
  const candidates = fs
    .readdirSync(libsDir)
    .filter((f) => f.endsWith('.jar') && !f.endsWith('-plain.jar') && !f.endsWith('-sources.jar'))
    .map((f) => path.join(libsDir, f));
  return candidates[0] ?? null;
}

function resolveTargetSpec(targetName) {
  const javaBin = resolveJavaExecutable();

  if (targetName === 'baseline-java-spring-m4') {
    const projectDir = path.join(REPO_ROOT, 'benchmarks', 'baseline-java-spring-m4');
    const libsDir = path.join(projectDir, 'build', 'libs');
    const jarPath = findRunnableJar(libsDir, 'baseline-java-spring-m4.jar') ?? findRunnableJar(libsDir, 'baseline-java-spring.jar');
    if (!jarPath) {
      throw new Error(
        `Runnable JAR not found in '${libsDir}'. Build baseline-java-spring-m4 first (e.g. gradlew bootJar).`
      );
    }
    return {
      name: targetName,
      command: javaBin,
      args: ['-jar', jarPath],
      cwd: projectDir,
      artifactPath: jarPath
    };
  }

  if (targetName === 'bench-01-rosetta-m4') {
    const projectDir = path.join(REPO_ROOT, 'examples', 'bench-01-rosetta-m4');
    const libsDir = path.join(projectDir, 'build');
    const jarPath = findRunnableJar(libsDir, 'bench-01-rosetta-m4.jar') ?? findRunnableJar(libsDir, 'bench-01-rosetta.jar');
    if (!jarPath) {
      throw new Error(
        `Rosetta Bench-01 M4 target JAR not found in '${libsDir}'. Compile M4 target first.`
      );
    }
    return {
      name: targetName,
      command: javaBin,
      args: ['-jar', jarPath],
      cwd: projectDir,
      artifactPath: jarPath
    };
  }

  throw new Error(
    `Unknown M4 target '${targetName}'. Supported targets: baseline-java-spring-m4, bench-01-rosetta-m4`
  );
}

function getAvailablePort() {
  return new Promise((resolve, reject) => {
    const server = net.createServer();
    server.unref();
    server.on('error', reject);
    server.listen(0, '127.0.0.1', () => {
      const address = server.address();
      const port = typeof address === 'object' && address ? address.port : null;
      server.close((err) => {
        if (err) {
          reject(err);
        } else if (!port) {
          reject(new Error('Failed to bind ephemeral TCP port'));
        } else {
          resolve(port);
        }
      });
    });
  });
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function readLogTail(logPath, maxChars = 2500) {
  if (!fs.existsSync(logPath)) {
    return '';
  }
  const text = fs.readFileSync(logPath, 'utf8');
  return text.length > maxChars ? text.slice(-maxChars) : text;
}

async function waitForHealth(baseUrl, childState, logPath, timeoutMs = 35_000) {
  const deadline = performance.now() + timeoutMs;
  const startedAt = performance.now();

  while (performance.now() < deadline) {
    if (childState.exited) {
      const tail = readLogTail(logPath);
      throw new Error(
        `Target process exited prematurely (code=${childState.code}, signal=${childState.signal}).\n` +
        `--- server.log tail ---\n${tail}`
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
      // Target still booting; retry until deadline
    }
    await sleep(250);
  }

  const tail = readLogTail(logPath);
  throw new Error(
    `Timed out waiting ${timeoutMs} ms for GET ${baseUrl}/health -> 200 {"status":"UP"}.\n` +
    `--- server.log tail ---\n${tail}`
  );
}

function runNodeScript(scriptPath, extraEnv) {
  return new Promise((resolve, reject) => {
    const child = spawn(process.execPath, [scriptPath], {
      cwd: TERMINALS_ROOT,
      env: { ...process.env, ...extraEnv },
      stdio: 'inherit'
    });
    child.on('error', reject);
    child.on('exit', (code, signal) => {
      if (signal) {
        resolve(1);
      } else {
        resolve(code ?? 1);
      }
    });
  });
}

async function terminateProcess(child, childState) {
  if (!child || childState.exited) {
    return;
  }
  const waitForExit = (timeoutMs) =>
    new Promise((resolve) => {
      if (childState.exited) {
        resolve(true);
        return;
      }
      const timer = setTimeout(() => {
        child.off('exit', onExit);
        resolve(false);
      }, timeoutMs);
      function onExit() {
        clearTimeout(timer);
        resolve(true);
      }
      child.once('exit', onExit);
    });

  try {
    child.kill('SIGTERM');
  } catch {
    // Ignore if already terminating
  }

  if (await waitForExit(3000)) {
    return;
  }

  if (process.platform === 'win32' && child.pid) {
    try {
      execFileSync('taskkill', ['/PID', String(child.pid), '/T', '/F'], { stdio: 'ignore' });
    } catch {
      // Process may have exited concurrently
    }
  } else {
    try {
      child.kill('SIGKILL');
    } catch {
      // Ignore
    }
  }

  await waitForExit(2000);
}

async function removeDirWithRetry(dirPath) {
  for (let attempt = 1; attempt <= 4; attempt += 1) {
    if (!fs.existsSync(dirPath)) {
      return;
    }
    try {
      fs.rmSync(dirPath, { recursive: true, force: true });
      return;
    } catch {
      await sleep(150 * attempt);
    }
  }
}

async function main() {
  const opts = parseArgs(process.argv.slice(2));
  const targetSpec = resolveTargetSpec(opts.target);
  const port = await getAvailablePort();
  const baseUrl = `http://127.0.0.1:${port}`;

  const stamp = new Date().toISOString().replaceAll(/[:.]/g, '-');
  const runDir = path.join(BENCH_OUT_DIR, `run-m4-${stamp}`);
  const dbDir = path.join(runDir, 'db');
  const exportDir = path.join(runDir, 'exports');
  const logPath = path.join(runDir, 'server.log');
  const blackboxReportPath = path.resolve(
    process.env.BENCH01_BLACKBOX_REPORT || path.join(BENCH_OUT_DIR, 'blackbox-result.json')
  );
  const faultsReportPath = path.resolve(
    process.env.BENCH01_FAULTS_REPORT || path.join(BENCH_OUT_DIR, 'faults-result.json')
  );

  fs.mkdirSync(BENCH_OUT_DIR, { recursive: true });
  fs.mkdirSync(dbDir, { recursive: true });
  fs.mkdirSync(exportDir, { recursive: true });

  const h2DbPath = path.join(dbDir, 'bench01').replaceAll('\\', '/');
  const dbUrl = `jdbc:h2:file:${h2DbPath};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=TRUE`;
  const jdbcDriverJar = resolveJdbcDriverJar(dbUrl);

  const sharedEnv = {
    SERVER_PORT: String(port),
    BENCH01_BASE_URL: baseUrl,
    BENCH01_DB_URL: dbUrl,
    BENCH01_DB_USER: 'sa',
    BENCH01_DB_PASSWORD: '',
    BENCH01_EXPORT_DIR: exportDir,
    BENCH01_SERVER_LOG: logPath,
    BENCH01_JDBC_DRIVER_JAR: jdbcDriverJar,
    BENCH01_BLACKBOX_REPORT: blackboxReportPath,
    BENCH01_FAULTS_REPORT: faultsReportPath
  };

  console.log(`[runner-m4] Target=${targetSpec.name} (${targetSpec.artifactPath})`);
  console.log(`[runner-m4] Port=${port}, DB=${dbUrl}`);
  console.log(`[runner-m4] Exports=${exportDir}`);

  const logFd = fs.openSync(logPath, 'a');
  const childState = { exited: false, code: null, signal: null };
  let child = null;
  let allPassed = false;

  const onSignal = async () => {
    await terminateProcess(child, childState);
    process.exit(130);
  };
  process.once('SIGINT', onSignal);
  process.once('SIGTERM', onSignal);

  try {
    child = spawn(targetSpec.command, targetSpec.args, {
      cwd: targetSpec.cwd,
      env: { ...process.env, ...sharedEnv },
      stdio: ['ignore', logFd, logFd]
    });
    child.on('exit', (code, signal) => {
      childState.exited = true;
      childState.code = code;
      childState.signal = signal;
    });

    const startupMs = await waitForHealth(baseUrl, childState, logPath, 35_000);
    console.log(`[runner-m4] Target healthy at ${baseUrl}/health in ${startupMs} ms`);

    const blackboxExit = await runNodeScript(path.join(SUITE_M4_DIR, 'run-blackbox-m4.mjs'), sharedEnv);
    const faultsExit = await runNodeScript(
      path.join(TERMINALS_ROOT, 'faults', 'run-fault-harness-m4.mjs'),
      sharedEnv
    );

    allPassed = blackboxExit === 0 && faultsExit === 0;
    console.log(
      `[runner-m4] Completed target=${targetSpec.name} | startupMs=${startupMs} | ` +
      `blackboxExit=${blackboxExit} | faultsExit=${faultsExit}`
    );
    console.log(`[runner-m4] Reports: ${blackboxReportPath}, ${faultsReportPath}`);

    if (!allPassed) {
      process.exitCode = 1;
    }
  } finally {
    process.off('SIGINT', onSignal);
    process.off('SIGTERM', onSignal);
    await terminateProcess(child, childState);
    try {
      fs.closeSync(logFd);
    } catch {
      // Ignore already closed fd
    }
    await sleep(250);
    await removeDirWithRetry(dbDir);
    await removeDirWithRetry(exportDir);
    if (!opts.keepLogs && allPassed) {
      await removeDirWithRetry(runDir);
    } else {
      console.log(`[runner-m4] Server log preserved at ${logPath}`);
    }
  }
}

await main();
