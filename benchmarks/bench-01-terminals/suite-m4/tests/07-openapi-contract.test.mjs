import assert from 'node:assert/strict';
import {
  assertOpenApiZeroAny,
  assertSchema,
  getCompiledSchemaNames,
  loadOpenApiSpec
} from '../openapi-validator-m4.mjs';
import { httpRequest, runTestCases } from '../test-helpers-m4.mjs';

export async function runSuite(ctx) {
  const { baseUrl } = ctx;

  return runTestCases('07-openapi-contract-m4', [
    {
      name: 'GET /health returns 200 matching M4 HealthResponse { status: "UP" }',
      fn: async () => {
        const res = await httpRequest(baseUrl, 'GET', '/health');
        assert.equal(res.status, 200, `Expected /health 200, got ${res.status}: ${res.rawText}`);
        assertSchema('HealthResponse', res.json, '07 health m4');
        assert.equal(res.json.status, 'UP');
      }
    },
    {
      name: 'Frozen spec/bench-01-m4-openapi.yaml passes Zero-any audit, compiles all M4 schemas, and declares all 6 /records operations',
      fn: async () => {
        const specDoc = loadOpenApiSpec();
        const audit = assertOpenApiZeroAny(specDoc, 'spec/bench-01-m4-openapi.yaml');
        const compiled = getCompiledSchemaNames();

        assert.deepEqual(specDoc.components?.schemas?.Currency?.enum, ['EUR', 'USD', 'GBP']);
        assert.deepEqual(specDoc.components?.schemas?.ExportFormat?.enum, ['JSON', 'CSV']);
        assert.ok(
          specDoc.components?.schemas?.ExportRecordResponse?.required?.includes('checksumSha256'),
          'ExportRecordResponse must require checksumSha256'
        );
        for (const schemaName of ['CreateRecordRequest', 'UpdateRecordRequest', 'RecordResponse', 'ExportedRecordFile']) {
          assert.ok(
            specDoc.components?.schemas?.[schemaName]?.required?.includes('currency'),
            `${schemaName} must require currency`
          );
        }

        return {
          schemaCount: audit.schemaCount,
          compiledSchemas: compiled,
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
        const audit = assertOpenApiZeroAny(res.json, 'live /v3/api-docs (M4)');
        return {
          liveOpenApiChecked: true,
          schemaCount: audit.schemaCount,
          checkedOperations: audit.checkedOperations
        };
      }
    }
  ]);
}
