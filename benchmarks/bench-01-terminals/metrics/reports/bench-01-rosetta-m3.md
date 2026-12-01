# Rosetta Bench-01 — Correctness & Cost Certificate (M3)

- **Target**: `bench-01-rosetta` (`Rosetta`)
- **Overall Status**: **PASS**
- **Completeness**: COMPLETE
- **Generated (UTC)**: `2026-11-24T21:47:23.483Z`
- **Build Convergence Iterations ($R$)**: 1

## 1. Multi-Tokenizer Code Footprint (KPI-1)

| Category | Files | Lines | Bytes | `o200k_base` | `cl100k_base` | `gemma_sentencepiece` |
|---|---:|---:|---:|---:|---:|---:|
| `production_source` | 1 | 155 | 6,489 | 1,901 | 1,851 | 2,220 |
| `resources_and_sql` | 1 | 20 | 865 | 219 | 211 | 251 |
| `build_config` | 1 | 6 | 150 | 56 | 56 | 67 |
| `tests` | 0 | 0 | 0 | 0 | 0 | 0 |
| `other` | 0 | 0 | 0 | 0 | 0 | 0 |
| **TOTAL (App without tests)** | **3** | **181** | **7,504** | **2,176** | **2,118** | **2,538** |
| **TOTAL (App with tests)** | **3** | **181** | **7,504** | **2,176** | **2,118** | **2,538** |

## 2. Black-Box Terminal Verification (Parity Harness)

| Status | Total Cases | Passed | Failed | Skipped | Pass Rate | Duration (ms) |
|---|---:|---:|---:|---:|---:|---:|
| **PASS** | 23 | 23 | 0 | 0 | 100.00% | 12,622 |

## 3. Fault-Injection & Diagnostic Log Bloat (KPI-2)

- **Fault Harness Status**: **PASS** (3/3 scenarios verified)

| Fault ID | Scenario | Status | HTTP | Error Code | Snippet Lines | Snippet Bytes | `o200k_base` | `cl100k_base` | `gemma_sp` |
|---|---|---|---:|---|---:|---:|---:|---:|---:|
| `FLT-1` | Database Constraint & Unmapped SQL Fault | PASS | 500 | `INTERNAL_ERROR` | 1 | 285 | 88 | 85 | 106 |
| `FLT-2` | Filesystem Export Obstacle / I/O Failure | PASS | 503 | `EXPORT_IO_FAILURE` | 1 | 290 | 95 | 91 | 105 |
| `FLT-3` | Concurrent Optimistic Lock Race & Filter/Pagination Invariants | PASS | 409 | `OPTIMISTIC_LOCK_CONFLICT` | 0 | 0 | 0 | 0 | 0 |
| **TOTAL DIAGNOSTIC BLOAT** | _2 snippets_ | - | - | - | **2** | **575** | **183** | **176** | **211** |

## 4. Test Execution Cost & Code Coverage (KPI-3)

### 4.1 JUnit Suite Timing Breakdown

_JUnit XML test results not present for this target._

### 4.2 JaCoCo Report-Level Coverage

_JaCoCo XML coverage report not present for this target._

## 5. Methodology & Completeness Checks

- **Tokenizers**: `o200k_base` (`js-tiktoken`), `cl100k_base` (`js-tiktoken`), `gemma_sentencepiece` (`@lenml/tokenizer-gemma`, offline bundled, `add_special_tokens=false`).
- **Checks**: tokens=`true`, blackbox=`true`, faults=`true`, junit=`false`, jacoco=`false`.
