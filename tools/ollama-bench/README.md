# Ollama Headless Blind-Test Runner (`$0` API Cost)

Runs an isolated blind-test agent loop against a local [Ollama](https://ollama.com/) instance using Rosetta v0.3 (`rosetta-compiler.jar`) and any external black-box suite (`run-blackbox.mjs`).

## Prerequisites

1. Build the Rosetta CLI fat-JAR:
   ```bash
   ./gradlew :compiler:rosettaCliJar
   ```
2. Pull a tool-calling coding model in Ollama (recommended for 32 GB RAM without NVIDIA GPU):
   ```bash
   ollama pull qwen3-coder:30b
   # or lighter alternative:
   ollama pull qwen2.5-coder:14b
   ```

## Run a Blind Test

```bash
node tools/ollama-bench/run-ollama-blind.mjs \
  --model qwen3-coder:30b \
  --spec path/to/SPEC.md \
  --suite path/to/run-blackbox.mjs \
  --skill skills/rosetta/SKILL.md \
  --out bench-out/ollama-exp2-r1
```

- Pass `--no-skill` to A/B test cold-start performance without `skills/rosetta/SKILL.md`.
- Outputs `app.ros`, `app.jar`, `usage.json` (real Ollama `prompt_eval_count` & `eval_count`, turns, tool calls, duration, pass/fail), and `transcript.json` in `--out`.
