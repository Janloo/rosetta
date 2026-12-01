# Rosetta Bench-01 — Correctness & Cost Certificate (M4)

- **Target**: `baseline-java-spring-m4` (`Java / Spring Boot (Gradle)`)
- **Overall Status**: **PASS**
- **Completeness**: COMPLETE
- **Generated (UTC)**: `2026-11-26T17:36:28.283Z`
- **Build Convergence Iterations ($R$)**: 2

## 1. Multi-Tokenizer Code Footprint (KPI-1)

| Category | Files | Lines | Bytes | `o200k_base` | `cl100k_base` | `gemma_sentencepiece` |
|---|---:|---:|---:|---:|---:|---:|
| `production_source` | 31 | 1,568 | 65,005 | 12,970 | 12,539 | 15,578 |
| `resources_and_sql` | 3 | 41 | 1,753 | 441 | 429 | 531 |
| `build_config` | 2 | 53 | 1,497 | 363 | 354 | 455 |
| `tests` | 4 | 747 | 38,157 | 8,408 | 7,818 | 9,735 |
| `other` | 0 | 0 | 0 | 0 | 0 | 0 |
| **TOTAL (App without tests)** | **36** | **1,662** | **68,255** | **13,774** | **13,322** | **16,564** |
| **TOTAL (App with tests)** | **40** | **2,409** | **106,412** | **22,182** | **21,140** | **26,299** |

## 2. Black-Box Terminal Verification (Parity Harness)

| Status | Total Cases | Passed | Failed | Skipped | Pass Rate | Duration (ms) |
|---|---:|---:|---:|---:|---:|---:|
| **PASS** | 26 | 26 | 0 | 0 | 100.00% | 25,165 |

## 3. Fault-Injection & Diagnostic Log Bloat (KPI-2)

- **Fault Harness Status**: **PASS** (3/3 scenarios verified)
- **Fault Repair Iterations ($R_{\text{fault}}$)**: 1

| Fault ID | Scenario | Status | HTTP | Error Code | Snippet Lines | Snippet Bytes | `o200k_base` | `cl100k_base` | `gemma_sp` |
|---|---|---|---:|---|---:|---:|---:|---:|---:|
| `FLT-1` | Database Constraint & Unmapped SQL Fault | PASS | 500 | `INTERNAL_ERROR` | 153 | 20,975 | 5,801 | 5,908 | 7,694 |
| `FLT-2` | Filesystem Export Obstacle / I/O Failure | PASS | 503 | `EXPORT_IO_FAILURE` | 59 | 7,280 | 2,107 | 2,130 | 2,790 |
| `FLT-3` | Concurrent Optimistic Lock Race & Filter/Pagination Invariants | PASS | 409 | `OPTIMISTIC_LOCK_CONFLICT` | 0 | 0 | 0 | 0 | 0 |
| **TOTAL DIAGNOSTIC BLOAT** | _2 snippets_ | - | - | - | **212** | **28,255** | **7,908** | **8,038** | **10,484** |

## 4. Test Execution Cost & Code Coverage (KPI-3)

### 4.1 JUnit Suite Timing Breakdown

| Tier | Suites | Tests | Passed | Failures | Errors | Skipped | Time (s) |
|---|---:|---:|---:|---:|---:|---:|---:|
| Unit & Web Tests | 3 | 14 | 14 | 0 | 0 | 0 | 3.268 |
| Integration Tests (`*IntegrationTest`) | 1 | 2 | 2 | 0 | 0 | 0 | 15.713 |
| **TOTAL SUITE** | **4** | **16** | **16** | **0** | **0** | **0** | **18.981** |

### 4.2 JaCoCo Report-Level Coverage

| Metric | Covered | Missed | Total | Coverage |
|---|---:|---:|---:|---:|
| `INSTRUCTION` | 1,618 | 337 | 1,955 | 82.76% |
| `BRANCH` | 67 | 51 | 118 | 56.78% |
| `LINE` | 346 | 63 | 409 | 84.60% |
| `METHOD` | 92 | 11 | 103 | 89.32% |
| `CLASS` | 30 | 0 | 30 | 100.00% |

## 5. Methodology & Completeness Checks

- **Tokenizers**: `o200k_base` (`js-tiktoken`), `cl100k_base` (`js-tiktoken`), `gemma_sentencepiece` (`@lenml/tokenizer-gemma`, offline bundled, `add_special_tokens=false`).
- **Checks**: tokens=`true`, blackbox=`true`, faults=`true`, junit=`true`, jacoco=`true`.
