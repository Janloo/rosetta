import assert from 'node:assert/strict';
import { getRecordById } from '../db-verifier-m4.mjs';
import {
  assertApiError,
  httpRequest,
  runTestCases,
  uniqueCode
} from '../test-helpers-m4.mjs';

export async function runSuite(ctx) {
  const { baseUrl } = ctx;
  let targetId = null;

  return runTestCases('05-delete-record-m4', [
    {
      name: 'DELETE /records/{id} returns 204 empty body, removes DB row, and causes subsequent GET to return 404',
      fn: async () => {
        const created = await httpRequest(baseUrl, 'POST', '/records', {
          body: { code: uniqueCode('DEL'), title: 'To Be Deleted', amount: 19.99, currency: 'GBP' }
        });
        assert.equal(created.status, 201, created.rawText);
        targetId = created.json.id;
        assert.ok((await getRecordById(targetId)) !== null, 'Record should exist before DELETE');

        const delRes = await httpRequest(baseUrl, 'DELETE', `/records/${targetId}`);
        assert.equal(delRes.status, 204, `Expected 204 No Content, got ${delRes.status}: ${delRes.rawText}`);
        assert.equal(delRes.rawText, '', 'DELETE 204 must return empty body');

        const dbRowAfter = await getRecordById(targetId);
        assert.equal(dbRowAfter, null, 'Record must be deleted from DB');

        const getAfter = await httpRequest(baseUrl, 'GET', `/records/${targetId}`);
        assertApiError(getAfter, 'ERR-NOT-FOUND', `/records/${targetId}`);
      }
    },
    {
      name: 'Second DELETE /records/{id} returns 404 RECORD_NOT_FOUND',
      fn: async () => {
        assert.ok(targetId, 'Precondition: targetId missing');
        const secondDel = await httpRequest(baseUrl, 'DELETE', `/records/${targetId}`);
        assertApiError(secondDel, 'ERR-NOT-FOUND', `/records/${targetId}`);
      }
    },
    {
      name: 'DELETE /records/{id} returns 400 BAD_REQUEST for malformed UUID',
      fn: async () => {
        const res = await httpRequest(baseUrl, 'DELETE', '/records/invalid-uuid');
        assertApiError(res, 'ERR-BAD-REQUEST', '/records/invalid-uuid');
      }
    }
  ]);
}
