# Rosetta Bench-01 — Correctness & Cost Certificate (M4)

- **Target**: `bench-01-rosetta-m4` (`Rosetta`)
- **Overall Status**: **PASS**
- **Completeness**: COMPLETE
- **Generated (UTC)**: `2026-11-26T17:36:28.742Z`
- **Build Convergence Iterations ($R$)**: 1

## 1. Multi-Tokenizer Code Footprint (KPI-1)

| Category | Files | Lines | Bytes | `o200k_base` | `cl100k_base` | `gemma_sentencepiece` |
|---|---:|---:|---:|---:|---:|---:|
| `production_source` | 1 | 166 | 7,428 | 2,169 | 2,113 | 2,528 |
| `resources_and_sql` | 1 | 22 | 1,013 | 257 | 248 | 293 |
| `build_config` | 1 | 6 | 153 | 58 | 58 | 70 |
| `tests` | 0 | 0 | 0 | 0 | 0 | 0 |
| `other` | 0 | 0 | 0 | 0 | 0 | 0 |
| **TOTAL (App without tests)** | **3** | **194** | **8,594** | **2,484** | **2,419** | **2,891** |
| **TOTAL (App with tests)** | **3** | **194** | **8,594** | **2,484** | **2,419** | **2,891** |

## 2. Black-Box Terminal Verification (Parity Harness)

| Status | Total Cases | Passed | Failed | Skipped | Pass Rate | Duration (ms) |
|---|---:|---:|---:|---:|---:|---:|
| **PASS** | 26 | 26 | 0 | 0 | 100.00% | 23,559 |

## 3. Fault-Injection & Diagnostic Log Bloat (KPI-2)

- **Fault Harness Status**: **PASS** (3/3 scenarios verified)
- **Fault Repair Iterations ($R_{\text{fault}}$)**: 1

| Fault ID | Scenario | Status | HTTP | Error Code | Snippet Lines | Snippet Bytes | `o200k_base` | `cl100k_base` | `gemma_sp` |
|---|---|---|---:|---|---:|---:|---:|---:|---:|
| `FLT-1` | Database Constraint & Unmapped SQL Fault | PASS | 500 | `INTERNAL_ERROR` | 1 | 285 | 87 | 84 | 106 |
| `FLT-2` | Filesystem Export Obstacle / I/O Failure | PASS | 503 | `EXPORT_IO_FAILURE` | 1 | 272 | 82 | 78 | 91 |
| `FLT-3` | Concurrent Optimistic Lock Race & Filter/Pagination Invariants | PASS | 409 | `OPTIMISTIC_LOCK_CONFLICT` | 0 | 0 | 0 | 0 | 0 |
| **TOTAL DIAGNOSTIC BLOAT** | _2 snippets_ | - | - | - | **2** | **557** | **169** | **162** | **197** |

## 4. Test Execution Cost & Code Coverage (KPI-3)

### 4.1 JUnit Suite Timing Breakdown

_JUnit XML test results not present for this target._

### 4.2 JaCoCo Report-Level Coverage

_JaCoCo XML coverage report not present for this target._

## 5. Methodology & Completeness Checks

- **Tokenizers**: `o200k_base` (`js-tiktoken`), `cl100k_base` (`js-tiktoken`), `gemma_sentencepiece` (`@lenml/tokenizer-gemma`, offline bundled, `add_special_tokens=false`).
- **Checks**: tokens=`true`, blackbox=`true`, faults=`true`, junit=`false`, jacoco=`false`.
