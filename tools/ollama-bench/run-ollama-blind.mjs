#!/usr/bin/env node
/**
 * Headless Blind-Test Runner for Rosetta on Local Ollama ($0 API cost).
 *
 * Drives any tool-calling local Ollama model (e.g. qwen3-coder:30b, qwen2.5-coder:14b)
 * through an isolated blind-test loop:
 *   read_file (spec + optional skill) -> write_file (app.ros) -> run_rosettac (check/compile)
 *   -> run_blackbox (start JAR -> execute suite -> stop JAR)
 *
 * Usage:
 *   node tools/ollama-bench/run-ollama-blind.mjs \
 *     --model qwen3-coder:30b \
 *     --spec path/to/SPEC.md \
 *     --suite path/to/run-blackbox.mjs \
 *     --skill skills/rosetta/SKILL.md \
 *     --out bench-out/ollama-run-1 \
 *     [--max-turns 30] [--num-ctx 32768] [--port 18941] [--ollama http://127.0.0.1:11434]
 */

import fs from 'node:fs';
import path from 'node:path';
import { spawn, spawnSync } from 'node:child_process';

function parseArgs(argv) {
  const args = {
    model: 'qwen3-coder:30b',
    mode: 'direct',
    spec: null,
    suite: null,
    skill: 'skills/rosetta/SKILL.md',
    out: 'bench-out/ollama-run',
    maxTurns: 12,
    numCtx: 32768,
    port: 18941,
    ollama: 'http://127.0.0.1:11434',
    noSkill: false,
  };
  for (let i = 2; i < argv.length; i++) {
    const k = argv[i];
    if (k === '--no-skill') { args.noSkill = true; continue; }
    const v = argv[++i];
    if (k === '--model') args.model = v;
    else if (k === '--mode') args.mode = v;
    else if (k === '--spec') args.spec = v;
    else if (k === '--suite') args.suite = v;
    else if (k === '--skill') args.skill = v;
    else if (k === '--out') args.out = v;
    else if (k === '--max-turns') args.maxTurns = Number(v);
    else if (k === '--num-ctx') args.numCtx = Number(v);
    else if (k === '--port') args.port = Number(v);
    else if (k === '--ollama') args.ollama = v;
  }
  if (!args.spec || !args.suite) {
    console.error('Usage: node run-ollama-blind.mjs --spec <SPEC.md> --suite <run-blackbox.mjs> [--model qwen3-coder:30b] [--mode direct|tools] [--skill skills/rosetta/SKILL.md | --no-skill] [--out dir]');
    process.exit(2);
  }
  return args;
}

function extractRosettaCode(text) {
  if (!text) return null;
  const fenced = text.match(/```(?:rosetta|ros)?\s*\r?\n([\s\S]*?)```/i);
  if (fenced && fenced[1] && fenced[1].includes('module ')) return fenced[1].trim() + '\n';
  const modIdx = text.indexOf('module ');
  if (modIdx >= 0) return text.slice(modIdx).trim() + '\n';
  return null;
}

const REPO_ROOT = path.resolve(process.cwd());
const COMPILER_JAR = path.join(REPO_ROOT, 'compiler', 'build', 'libs', 'rosetta-compiler.jar');

const TOOLS = [
  {
    type: 'function',
    function: {
      name: 'read_file',
      description: 'Read a text file from the allowed workspace (spec, skill, example, or your own output file).',
      parameters: {
        type: 'object',
        properties: { file_path: { type: 'string', description: 'Path relative to workspace or output directory' } },
        required: ['file_path'],
      },
    },
  },
  {
    type: 'function',
    function: {
      name: 'write_file',
      description: 'Write or overwrite a file inside your isolated output directory (e.g. app.ros).',
      parameters: {
        type: 'object',
        properties: {
          file_name: { type: 'string', description: 'Relative file name inside output dir, e.g. app.ros' },
          content: { type: 'string', description: 'Full UTF-8 file contents' },
        },
        required: ['file_name', 'content'],
      },
    },
  },
  {
    type: 'function',
    function: {
      name: 'run_rosettac',
      description: 'Run the Rosetta compiler CLI: check, fmt, smt, ports, or compile (jvm:21).',
      parameters: {
        type: 'object',
        properties: {
          command: { type: 'string', enum: ['check', 'fmt', 'smt', 'ports', 'compile'] },
          file_name: { type: 'string', description: 'Relative .ros file inside output dir (default app.ros)' },
        },
        required: ['command'],
      },
    },
  },
  {
    type: 'function',
    function: {
      name: 'run_blackbox',
      description: 'Compile app.ros (if needed), start the server on a fresh in-memory DB, run the black-box suite, and stop the server.',
      parameters: {
        type: 'object',
        properties: {
          file_name: { type: 'string', description: 'Relative .ros file inside output dir (default app.ros)' },
        },
      },
    },
  },
];

async function sleep(ms) {
  return new Promise((r) => setTimeout(r, ms));
}

async function waitForHealth(port, timeoutMs = 10000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    for (const p of ['/api/health', '/health']) {
      try {
        const res = await fetch(`http://127.0.0.1:${port}${p}`);
        if (res.ok) return true;
      } catch { /* retry */ }
    }
    await sleep(200);
  }
  return false;
}

async function runBlackbox(outDir, rosFile, suitePath, port) {
  const jarPath = path.join(outDir, 'app.jar');
  const comp = spawnSync('java', ['-jar', COMPILER_JAR, 'compile', '--target', 'jvm:21', rosFile, jarPath], {
    encoding: 'utf8',
    timeout: 60000,
  });
  if (comp.status !== 0) {
    return { ok: false, stage: 'compile', output: (comp.stdout + '\n' + comp.stderr).trim() };
  }

  const dbUrl = `jdbc:h2:mem:ollama_bb_${Date.now()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;LOCK_TIMEOUT=10000;DB_CLOSE_DELAY=-1`;
  const proc = spawn('java', ['-Xverify:all', '-jar', jarPath], {
    env: { ...process.env, SERVER_PORT: String(port), SERVER_ADDRESS: '127.0.0.1', ROSETTA_DB_URL: dbUrl },
    stdio: ['ignore', 'pipe', 'pipe'],
  });

  let srvLogs = '';
  proc.stdout.on('data', (d) => { srvLogs += d.toString(); });
  proc.stderr.on('data', (d) => { srvLogs += d.toString(); });

  try {
    const ready = await waitForHealth(port, 12000);
    if (!ready) {
      return { ok: false, stage: 'boot', output: `Server did not become healthy on :${port}.\nLogs:\n${srvLogs.slice(0, 2000)}` };
    }
    const bb = spawnSync('node', [suitePath, '--base', `http://127.0.0.1:${port}`], {
      encoding: 'utf8',
      timeout: 60000,
    });
    const out = (bb.stdout + '\n' + bb.stderr).trim();
    return { ok: bb.status === 0, stage: 'blackbox', exitCode: bb.status, output: out };
  } finally {
    try { proc.kill('SIGKILL'); } catch { /* ignore */ }
  }
}

function isAllowedRead(resolved, allowedRoots) {
  const norm = path.resolve(resolved).toLowerCase();
  return allowedRoots.some((r) => norm.startsWith(path.resolve(r).toLowerCase()));
}

async function main() {
  const args = parseArgs(process.argv);
  if (!fs.existsSync(COMPILER_JAR)) {
    console.error(`Missing compiler jar at ${COMPILER_JAR}. Build it first with: ./gradlew :compiler:rosettaCliJar`);
    process.exit(1);
  }

  const outDir = path.resolve(args.out);
  fs.mkdirSync(outDir, { recursive: true });
  const specPath = path.resolve(args.spec);
  const suitePath = path.resolve(args.suite);
  const skillPath = args.noSkill ? null : path.resolve(args.skill);

  const allowedRoots = [outDir, path.dirname(specPath)];
  if (skillPath && fs.existsSync(skillPath)) {
    allowedRoots.push(path.dirname(skillPath));
  }

  const systemPrompt = [
    'You are an autonomous backend engineer implementing a REST API strictly in the Rosetta v0.3 language (.ros).',
    'Rules:',
    '1. All application logic MUST live in app.ros inside your output directory.',
    '2. Start by reading the API specification (and the Rosetta skill/example if provided).',
    '3. Write app.ros with write_file, validate with run_rosettac(check), and verify with run_blackbox.',
    '4. Iterate until run_blackbox passes 100% of cases, then reply with a brief summary.',
  ].join('\n');

  const userPrompt = [
    `Specification file: ${specPath}`,
    skillPath ? `Rosetta skill/primer: ${skillPath} (also read ${path.join(path.dirname(skillPath), 'examples', 'inventory.ros')})` : 'No skill provided; use run_rosettac(ports) to inspect built-in ports.',
    'Implement the complete API in app.ros and verify it with run_blackbox.',
  ].join('\n');

  const messages = [
    { role: 'system', content: systemPrompt },
    { role: 'user', content: userPrompt },
  ];

  const stats = {
    model: args.model,
    mode: args.mode,
    spec: specPath,
    suite: suitePath,
    skill: skillPath,
    turns: 0,
    toolCalls: 0,
    promptTokens: 0,
    completionTokens: 0,
    totalTokens: 0,
    startedAt: new Date().toISOString(),
    durationMs: 0,
    lastBlackbox: null,
  };

  const t0 = Date.now();

  if (args.mode === 'direct') {
    const specText = fs.readFileSync(specPath, 'utf8');
    const skillText = skillPath && fs.existsSync(skillPath) ? fs.readFileSync(skillPath, 'utf8') : '';
    const exPath = skillPath ? path.join(path.dirname(skillPath), 'examples', 'inventory.ros') : null;
    const exText = exPath && fs.existsSync(exPath) ? fs.readFileSync(exPath, 'utf8') : '';

    const directMessages = [
      {
        role: 'system',
        content: 'You are an expert Rosetta v0.3 compiler engineer. Reply ONLY with the complete, valid app.ros file inside a single ```rosetta ... ``` code fence. No explanations outside the fence.',
      },
      {
        role: 'user',
        content: [
          skillText ? `# ROSETTA v0.3 PRIMER\n${skillText}` : '',
          exText ? `# VERIFIED EXAMPLE (inventory.ros)\n\`\`\`rosetta\n${exText}\n\`\`\`` : '',
          `# TARGET API SPECIFICATION\n${specText}`,
          'Write the complete app.ros implementing the target specification inside a single ```rosetta ... ``` block.',
        ].filter(Boolean).join('\n\n'),
      },
    ];

    const rosFile = path.join(outDir, 'app.ros');
    for (let turn = 1; turn <= args.maxTurns; turn++) {
      stats.turns = turn;
      const res = await fetch(`${args.ollama}/api/chat`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          model: args.model,
          messages: directMessages,
          stream: false,
          options: { temperature: 0.1, num_ctx: args.numCtx },
        }),
      });
      if (!res.ok) throw new Error(`Ollama API error ${res.status}: ${await res.text()}`);
      const data = await res.json();
      stats.promptTokens += data.prompt_eval_count || 0;
      stats.completionTokens += data.eval_count || 0;
      stats.totalTokens = stats.promptTokens + stats.completionTokens;

      const content = data.message?.content || '';
      directMessages.push({ role: 'assistant', content });
      const code = extractRosettaCode(content);
      if (!code) {
        console.log(`[turn ${turn}] prompt=${data.prompt_eval_count || 0} out=${data.eval_count || 0} NO_CODE_BLOCK`);
        directMessages.push({ role: 'user', content: 'No ```rosetta code block found. Output ONLY the complete app.ros inside ```rosetta ... ```.' });
        continue;
      }

      fs.writeFileSync(rosFile, code, 'utf8');
      const chk = spawnSync('java', ['-jar', COMPILER_JAR, 'check', rosFile], { encoding: 'utf8', timeout: 60000 });
      if (chk.status !== 0) {
        const diag = (chk.stdout + '\n' + chk.stderr).trim();
        console.log(`[turn ${turn}] prompt=${data.prompt_eval_count || 0} out=${data.eval_count || 0} CHECK_FAIL: ${diag.split('\n')[0]}`);
        directMessages.push({
          role: 'user',
          content: `rosettac check failed with diagnostic:\n${diag.slice(0, 4000)}\nFix the issue and output the complete updated app.ros inside \`\`\`rosetta ... \`\`\`.`,
        });
        continue;
      }

      console.log(`[turn ${turn}] prompt=${data.prompt_eval_count || 0} out=${data.eval_count || 0} CHECK_OK -> running blackbox...`);
      const bb = await runBlackbox(outDir, rosFile, suitePath, args.port);
      stats.lastBlackbox = bb;
      if (bb.ok) {
        console.log(`Black-box suite PASSED 100% at turn ${turn}!`);
        break;
      }
      const failLines = bb.output.split('\n').filter((l) => l.includes('FAIL') || l.includes('PASSED')).join('\n');
      console.log(`[turn ${turn}] BLACKBOX_FAIL:\n${failLines.slice(0, 600)}`);
      directMessages.push({
        role: 'user',
        content: `Compilation succeeded, but black-box tests failed:\n${failLines.slice(0, 6000)}\nFix the failing cases and output the complete updated app.ros inside \`\`\`rosetta ... \`\`\`.`,
      });
    }

    stats.durationMs = Date.now() - t0;
    fs.writeFileSync(path.join(outDir, 'usage.json'), JSON.stringify(stats, null, 2));
    fs.writeFileSync(path.join(outDir, 'transcript.json'), JSON.stringify(directMessages, null, 2));
    console.log(`\nSummary saved to ${path.join(outDir, 'usage.json')}`);
    console.log(JSON.stringify({
      model: stats.model,
      mode: stats.mode,
      turns: stats.turns,
      promptTokens: stats.promptTokens,
      completionTokens: stats.completionTokens,
      totalTokens: stats.totalTokens,
      durationSec: (stats.durationMs / 1000).toFixed(1),
      passed: Boolean(stats.lastBlackbox && stats.lastBlackbox.ok),
    }, null, 2));
    return;
  }

  for (let turn = 1; turn <= args.maxTurns; turn++) {
    stats.turns = turn;
    const res = await fetch(`${args.ollama}/api/chat`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        model: args.model,
        messages,
        tools: TOOLS,
        stream: false,
        options: { temperature: 0.1, num_ctx: args.numCtx },
      }),
    });
    if (!res.ok) {
      throw new Error(`Ollama API error ${res.status}: ${await res.text()}`);
    }
    const data = await res.json();
    stats.promptTokens += data.prompt_eval_count || 0;
    stats.completionTokens += data.eval_count || 0;
    stats.totalTokens = stats.promptTokens + stats.completionTokens;

    const msg = data.message;
    messages.push(msg);

    const calls = msg.tool_calls || [];
    console.log(`[turn ${turn}] prompt=${data.prompt_eval_count || 0} out=${data.eval_count || 0} tools=${calls.length}`);

    if (calls.length === 0) {
      console.log('Agent finished:', (msg.content || '').slice(0, 400));
      break;
    }

    for (const tc of calls) {
      stats.toolCalls++;
      const name = tc.function.name;
      const fnArgs = typeof tc.function.arguments === 'string'
        ? JSON.parse(tc.function.arguments)
        : (tc.function.arguments || {});

      let resultText = '';
      if (name === 'read_file') {
        const candidate = path.isAbsolute(fnArgs.file_path)
          ? fnArgs.file_path
          : (fs.existsSync(path.join(outDir, fnArgs.file_path))
              ? path.join(outDir, fnArgs.file_path)
              : path.resolve(REPO_ROOT, fnArgs.file_path));
        if (!isAllowedRead(candidate, allowedRoots) || !fs.existsSync(candidate)) {
          resultText = `ERROR: Access denied or file not found: ${fnArgs.file_path}`;
        } else {
          resultText = fs.readFileSync(candidate, 'utf8');
        }
      } else if (name === 'write_file') {
        const target = path.resolve(outDir, fnArgs.file_name || 'app.ros');
        if (!isAllowedRead(target, [outDir])) {
          resultText = 'ERROR: Cannot write outside output directory';
        } else {
          fs.mkdirSync(path.dirname(target), { recursive: true });
          fs.writeFileSync(target, fnArgs.content || '', 'utf8');
          resultText = `OK: Wrote ${(fnArgs.content || '').length} bytes to ${path.basename(target)}`;
        }
      } else if (name === 'run_rosettac') {
        const cmd = fnArgs.command;
        const rosFile = path.resolve(outDir, fnArgs.file_name || 'app.ros');
        let cliArgs;
        if (cmd === 'ports') cliArgs = ['-jar', COMPILER_JAR, 'ports', '--json'];
        else if (cmd === 'compile') cliArgs = ['-jar', COMPILER_JAR, 'compile', '--target', 'jvm:21', rosFile, path.join(outDir, 'app.jar')];
        else cliArgs = ['-jar', COMPILER_JAR, cmd, rosFile];
        const r = spawnSync('java', cliArgs, { encoding: 'utf8', timeout: 60000 });
        resultText = `exit=${r.status}\n${(r.stdout + '\n' + r.stderr).trim()}`;
      } else if (name === 'run_blackbox') {
        const rosFile = path.resolve(outDir, fnArgs.file_name || 'app.ros');
        const bb = await runBlackbox(outDir, rosFile, suitePath, args.port);
        stats.lastBlackbox = bb;
        resultText = `ok=${bb.ok} stage=${bb.stage}\n${bb.output}`;
      } else {
        resultText = `ERROR: Unknown tool ${name}`;
      }

      messages.push({ role: 'tool', content: resultText.slice(0, 16000) });
    }

    if (stats.lastBlackbox && stats.lastBlackbox.ok) {
      console.log(`Black-box suite PASSED 100% at turn ${turn}!`);
      break;
    }
  }

  stats.durationMs = Date.now() - t0;
  fs.writeFileSync(path.join(outDir, 'usage.json'), JSON.stringify(stats, null, 2));
  fs.writeFileSync(path.join(outDir, 'transcript.json'), JSON.stringify(messages, null, 2));
  console.log(`\nSummary saved to ${path.join(outDir, 'usage.json')}`);
  console.log(JSON.stringify({
    model: stats.model,
    turns: stats.turns,
    toolCalls: stats.toolCalls,
    promptTokens: stats.promptTokens,
    completionTokens: stats.completionTokens,
    totalTokens: stats.totalTokens,
    durationSec: (stats.durationMs / 1000).toFixed(1),
    passed: Boolean(stats.lastBlackbox && stats.lastBlackbox.ok),
  }, null, 2));
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
