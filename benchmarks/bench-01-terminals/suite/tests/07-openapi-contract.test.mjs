import assert from 'node:assert/strict';
import {
  assertOpenApiZeroAny,
  assertSchema,
  loadOpenApiSpec
} from '../openapi-validator.mjs';
import { httpRequest, runTestCases } from '../test-helpers.mjs';

export async function runSuite(ctx) {
  const { baseUrl } = ctx;

  return runTestCases('07-openapi-contract', [
    {
      name: 'GET /health returns 200 matching HealthResponse { status: "UP" }',
      fn: async () => {
        const res = await httpRequest(baseUrl, 'GET', '/health');
        assert.equal(res.status, 200, `Expected /health 200, got ${res.status}: ${res.rawText}`);
        assertSchema('HealthResponse', res.json, '07 health');
        assert.equal(res.json.status, 'UP');
      }
    },
    {
      name: 'Frozen spec/bench-01-openapi.yaml passes Zero-any audit and declares all 6 /records operations',
      fn: async () => {
        const specDoc = loadOpenApiSpec();
        const audit = assertOpenApiZeroAny(specDoc, 'spec/bench-01-openapi.yaml');
        return {
          schemaCount: audit.schemaCount,
          checkedOperations: audit.checkedOperations
        };
      }
    },
    {
      name: 'Live /v3/api-docs (when exposed with 200) passes Zero-any audit and declares all 6 /records operations',
      fn: async () => {
        const res = await httpRequest(baseUrl, 'GET', '/v3/api-docs');
        if (res.status === 404) {
          return { liveOpenApiChecked: false, reason: '/v3/api-docs returned 404 (not exposed by target)' };
        }
        assert.equal(res.status, 200, `Expected /v3/api-docs 200 or 404, got ${res.status}: ${res.rawText}`);
        assert.ok(res.json !== null, 'Live /v3/api-docs did not return valid JSON');
        const audit = assertOpenApiZeroAny(res.json, 'live /v3/api-docs');
        return {
          liveOpenApiChecked: true,
          schemaCount: audit.schemaCount,
          checkedOperations: audit.checkedOperations
        };
      }
    }
  ]);
}
