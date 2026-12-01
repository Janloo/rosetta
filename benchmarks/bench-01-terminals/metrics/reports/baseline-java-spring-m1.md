# Rosetta Bench-01 — Correctness & Cost Certificate (M1)

- **Target**: `baseline-java-spring` (`Java / Spring Boot (Gradle)`)
- **Overall Status**: **PASS**
- **Completeness**: COMPLETE
- **Generated (UTC)**: `2026-11-22T21:48:57.926Z`
- **Build Convergence Iterations ($R$)**: 2

## 1. Multi-Tokenizer Code Footprint (KPI-1)

| Category | Files | Lines | Bytes | `o200k_base` | `cl100k_base` | `gemma_sentencepiece` |
|---|---:|---:|---:|---:|---:|---:|
| `production_source` | 29 | 1,396 | 58,284 | 11,597 | 11,200 | 13,947 |
| `resources_and_sql` | 2 | 36 | 1,438 | 362 | 353 | 446 |
| `build_config` | 2 | 53 | 1,491 | 359 | 350 | 449 |
| `tests` | 4 | 635 | 30,488 | 6,612 | 6,147 | 7,734 |
| `other` | 0 | 0 | 0 | 0 | 0 | 0 |
| **TOTAL (App without tests)** | **33** | **1,485** | **61,213** | **12,318** | **11,903** | **14,842** |
| **TOTAL (App with tests)** | **37** | **2,120** | **91,701** | **18,930** | **18,050** | **22,576** |

## 2. Black-Box Terminal Verification (Parity Harness)

| Status | Total Cases | Passed | Failed | Skipped | Pass Rate | Duration (ms) |
|---|---:|---:|---:|---:|---:|---:|
| **PASS** | 23 | 23 | 0 | 0 | 100.00% | 15,380 |

## 3. Fault-Injection & Diagnostic Log Bloat (KPI-2)

- **Fault Harness Status**: **PASS** (3/3 scenarios verified)

| Fault ID | Scenario | Status | HTTP | Error Code | Snippet Lines | Snippet Bytes | `o200k_base` | `cl100k_base` | `gemma_sp` |
|---|---|---|---:|---|---:|---:|---:|---:|---:|
| `FLT-1` | Database Constraint & Unmapped SQL Fault | PASS | 500 | `INTERNAL_ERROR` | 153 | 20,886 | 5,788 | 5,895 | 7,668 |
| `FLT-2` | Filesystem Export Obstacle / I/O Failure | PASS | 503 | `EXPORT_IO_FAILURE` | 59 | 7,274 | 2,102 | 2,125 | 2,783 |
| `FLT-3` | Concurrent Optimistic Lock Race & Filter/Pagination Invariants | PASS | 409 | `OPTIMISTIC_LOCK_CONFLICT` | 0 | 0 | 0 | 0 | 0 |
| **TOTAL DIAGNOSTIC BLOAT** | _2 snippets_ | - | - | - | **212** | **28,160** | **7,890** | **8,020** | **10,451** |

## 4. Test Execution Cost & Code Coverage (KPI-3)

### 4.1 JUnit Suite Timing Breakdown

| Tier | Suites | Tests | Passed | Failures | Errors | Skipped | Time (s) |
|---|---:|---:|---:|---:|---:|---:|---:|
| Unit & Web Tests | 3 | 14 | 14 | 0 | 0 | 0 | 2.810 |
| Integration Tests (`*IntegrationTest`) | 1 | 2 | 2 | 0 | 0 | 0 | 16.930 |
| **TOTAL SUITE** | **4** | **16** | **16** | **0** | **0** | **0** | **19.740** |

### 4.2 JaCoCo Report-Level Coverage

| Metric | Covered | Missed | Total | Coverage |
|---|---:|---:|---:|---:|
| `INSTRUCTION` | 1,369 | 306 | 1,675 | 81.73% |
| `BRANCH` | 53 | 45 | 98 | 54.08% |
| `LINE` | 294 | 56 | 350 | 84.00% |
| `METHOD` | 84 | 11 | 95 | 88.42% |
| `CLASS` | 28 | 0 | 28 | 100.00% |

## 5. Methodology & Completeness Checks

- **Tokenizers**: `o200k_base` (`js-tiktoken`), `cl100k_base` (`js-tiktoken`), `gemma_sentencepiece` (`@lenml/tokenizer-gemma`, offline bundled, `add_special_tokens=false`).
- **Checks**: tokens=`true`, blackbox=`true`, faults=`true`, junit=`true`, jacoco=`true`.
