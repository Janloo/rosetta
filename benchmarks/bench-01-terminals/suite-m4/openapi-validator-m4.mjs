import fs from 'node:fs';
import { fileURLToPath } from 'node:url';
import Ajv2020 from 'ajv/dist/2020.js';
import addFormats from 'ajv-formats';
import YAML from 'yaml';
import { assertOpenApiZeroAny, auditOpenApiZeroAny } from '../suite/openapi-validator.mjs';

const M4_SPEC_PATH = fileURLToPath(new URL('../spec/bench-01-m4-openapi.yaml', import.meta.url));

let cachedSpec = null;
let cachedAjv = null;

export { assertOpenApiZeroAny, auditOpenApiZeroAny };

export function loadOpenApiSpec() {
  if (!cachedSpec) {
    const raw = fs.readFileSync(M4_SPEC_PATH, 'utf8');
    cachedSpec = YAML.parse(raw);
  }
  return cachedSpec;
}

function getAjvInstance() {
  if (!cachedAjv) {
    const spec = loadOpenApiSpec();
    const ajv = new Ajv2020({ strict: true, allErrors: true });
    addFormats(ajv);

    const schemas = spec?.components?.schemas ?? {};
    for (const [name, schema] of Object.entries(schemas)) {
      ajv.addSchema(schema, `#/components/schemas/${name}`);
    }
    for (const name of Object.keys(schemas)) {
      if (!ajv.getSchema(`#/components/schemas/${name}`)) {
        throw new Error(`Failed to compile M4 OpenAPI schema: ${name}`);
      }
    }
    cachedAjv = ajv;
  }
  return cachedAjv;
}

export function getCompiledSchemaNames() {
  const spec = loadOpenApiSpec();
  getAjvInstance();
  return Object.keys(spec?.components?.schemas ?? {});
}

export function validateSchema(schemaName, payload) {
  const ajv = getAjvInstance();
  const validate = ajv.getSchema(`#/components/schemas/${schemaName}`);
  if (!validate) {
    throw new Error(`Unknown M4 OpenAPI component schema '${schemaName}'`);
  }
  const valid = Boolean(validate(payload));
  return {
    valid,
    errors: validate.errors ? [...validate.errors] : []
  };
}

export function assertSchema(schemaName, payload, contextLabel = '') {
  const { valid, errors } = validateSchema(schemaName, payload);
  if (!valid) {
    const formatted = errors
      .map((e) => `${e.instancePath || '<root>'} ${e.message} (${JSON.stringify(e.params)})`)
      .join('; ');
    const prefix = contextLabel ? `[${contextLabel}] ` : '';
    const preview = JSON.stringify(payload);
    const clipped = preview && preview.length > 400 ? `${preview.slice(0, 400)}...` : preview;
    throw new Error(`${prefix}M4 schema '${schemaName}' validation failed: ${formatted}. Payload: ${clipped}`);
  }
}
