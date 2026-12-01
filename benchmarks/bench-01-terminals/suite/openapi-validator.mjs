import fs from 'node:fs';
import { fileURLToPath } from 'node:url';
import Ajv2020 from 'ajv/dist/2020.js';
import addFormats from 'ajv-formats';
import YAML from 'yaml';

const SPEC_PATH = fileURLToPath(new URL('../spec/bench-01-openapi.yaml', import.meta.url));
const REQUIRED_RECORD_OPERATIONS = [
  { path: '/records', method: 'post', successStatuses: ['201', '200'], requireBodySchema: true },
  { path: '/records', method: 'get', successStatuses: ['200'], requireBodySchema: true },
  { path: '/records/{id}', method: 'get', successStatuses: ['200'], requireBodySchema: true },
  { path: '/records/{id}', method: 'put', successStatuses: ['200'], requireBodySchema: true },
  { path: '/records/{id}', method: 'delete', successStatuses: ['204', '200'], requireBodySchema: false },
  { path: '/records/{id}/export', method: 'post', successStatuses: ['200'], requireBodySchema: true }
];

let cachedSpec = null;
let cachedAjv = null;

export function loadOpenApiSpec() {
  if (!cachedSpec) {
    const raw = fs.readFileSync(SPEC_PATH, 'utf8');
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
        throw new Error(`Failed to compile OpenAPI schema: ${name}`);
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
    throw new Error(`Unknown OpenAPI component schema '${schemaName}'`);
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
    throw new Error(`${prefix}Schema '${schemaName}' validation failed: ${formatted}. Payload: ${clipped}`);
  }
}

function resolveLocalRef(doc, ref) {
  if (typeof ref !== 'string' || !ref.startsWith('#/')) {
    return null;
  }
  const parts = ref.slice(2).split('/').map((p) => p.replaceAll('~1', '/').replaceAll('~0', '~'));
  let cur = doc;
  for (const part of parts) {
    if (cur == null || typeof cur !== 'object') {
      return null;
    }
    cur = cur[part];
  }
  return cur ?? null;
}

function isPlainObject(v) {
  return v !== null && typeof v === 'object' && !Array.isArray(v);
}

function auditSchemaNode(node, location, doc, violations, visited = new Set()) {
  if (!isPlainObject(node)) {
    violations.push(`${location}: schema node is not an object`);
    return;
  }
  if (visited.has(node)) {
    return;
  }
  visited.add(node);

  if (typeof node.$ref === 'string') {
    if (node.$ref.startsWith('#/')) {
      const target = resolveLocalRef(doc, node.$ref);
      if (!target) {
        violations.push(`${location}: broken $ref '${node.$ref}'`);
      }
    }
    return;
  }

  const hasCombinator = Array.isArray(node.allOf) || Array.isArray(node.oneOf) || Array.isArray(node.anyOf);
  const hasType = typeof node.type === 'string' || Array.isArray(node.type);
  const hasEnumOrConst = Array.isArray(node.enum) || Object.hasOwn(node, 'const');
  const hasObjectShape = isPlainObject(node.properties) || isPlainObject(node.additionalProperties);

  if (!hasType && !hasCombinator && !hasEnumOrConst && !hasObjectShape) {
    violations.push(`${location}: untyped 'any' schema (missing type, $ref, combinator, enum, or properties)`);
    return;
  }

  if (node.additionalProperties === true) {
    violations.push(`${location}: additionalProperties: true without typed schema is forbidden (Zero-any)`);
  }

  const declaresObject =
    node.type === 'object' ||
    (Array.isArray(node.type) && node.type.includes('object')) ||
    isPlainObject(node.properties) ||
    Object.hasOwn(node, 'additionalProperties');

  if (declaresObject) {
    const propEntries = isPlainObject(node.properties) ? Object.entries(node.properties) : [];
    const hasTypedAdditionalProps = isPlainObject(node.additionalProperties);
    if (propEntries.length === 0 && !hasTypedAdditionalProps) {
      violations.push(`${location}: untyped object schema lacking properties or typed additionalProperties`);
    }
    for (const [propName, propSchema] of propEntries) {
      auditSchemaNode(propSchema, `${location}.properties.${propName}`, doc, violations, visited);
    }
    if (hasTypedAdditionalProps) {
      auditSchemaNode(node.additionalProperties, `${location}.additionalProperties`, doc, violations, visited);
    }
  }

  const declaresArray = node.type === 'array' || (Array.isArray(node.type) && node.type.includes('array'));
  if (declaresArray) {
    if (!isPlainObject(node.items)) {
      violations.push(`${location}: array schema missing typed items`);
    } else {
      auditSchemaNode(node.items, `${location}.items`, doc, violations, visited);
    }
  }

  for (const key of ['allOf', 'oneOf', 'anyOf']) {
    if (Array.isArray(node[key])) {
      node[key].forEach((sub, idx) => {
        auditSchemaNode(sub, `${location}.${key}[${idx}]`, doc, violations, visited);
      });
    }
  }
  if (isPlainObject(node.not)) {
    auditSchemaNode(node.not, `${location}.not`, doc, violations, visited);
  }
}

/**
 * Recursively audits an OpenAPI 3.0/3.1 document for Zero-any strictness
 * and verifies all 6 Bench-01 /records operations declare typed response schemas.
 */
export function auditOpenApiZeroAny(openApiDoc) {
  const violations = [];
  const checkedOperations = [];

  if (!isPlainObject(openApiDoc)) {
    return { ok: false, violations: ['OpenAPI document is not a JSON object'], checkedOperations, schemaCount: 0 };
  }

  const paths = openApiDoc.paths;
  if (!isPlainObject(paths)) {
    violations.push('OpenAPI document missing paths object');
  }

  const schemas = openApiDoc.components?.schemas;
  if (!isPlainObject(schemas) || Object.keys(schemas).length === 0) {
    violations.push('OpenAPI document missing components.schemas');
  } else {
    for (const [name, schema] of Object.entries(schemas)) {
      auditSchemaNode(schema, `components.schemas.${name}`, openApiDoc, violations);
    }
  }

  if (isPlainObject(paths)) {
    for (const [routePath, pathItem] of Object.entries(paths)) {
      if (!isPlainObject(pathItem)) {
        continue;
      }
      if (Array.isArray(pathItem.parameters)) {
        pathItem.parameters.forEach((param, idx) => {
          const resolved = param?.$ref ? resolveLocalRef(openApiDoc, param.$ref) : param;
          if (resolved?.schema) {
            auditSchemaNode(resolved.schema, `paths.${routePath}.parameters[${idx}].schema`, openApiDoc, violations);
          }
        });
      }
      for (const method of ['get', 'post', 'put', 'patch', 'delete']) {
        const op = pathItem[method];
        if (!isPlainObject(op)) {
          continue;
        }
        if (Array.isArray(op.parameters)) {
          op.parameters.forEach((param, idx) => {
            const resolved = param?.$ref ? resolveLocalRef(openApiDoc, param.$ref) : param;
            if (resolved?.schema) {
              auditSchemaNode(resolved.schema, `paths.${routePath}.${method}.parameters[${idx}].schema`, openApiDoc, violations);
            }
          });
        }
        if (isPlainObject(op.requestBody)) {
          const reqBody = op.requestBody.$ref ? resolveLocalRef(openApiDoc, op.requestBody.$ref) : op.requestBody;
          for (const [mediaType, mediaObj] of Object.entries(reqBody?.content ?? {})) {
            if (!isPlainObject(mediaObj?.schema)) {
              violations.push(`paths.${routePath}.${method}.requestBody.${mediaType}: missing schema`);
            } else {
              auditSchemaNode(mediaObj.schema, `paths.${routePath}.${method}.requestBody.${mediaType}.schema`, openApiDoc, violations);
            }
          }
        }
        for (const [statusCode, resp] of Object.entries(op.responses ?? {})) {
          const resolvedResp = resp?.$ref ? resolveLocalRef(openApiDoc, resp.$ref) : resp;
          for (const [mediaType, mediaObj] of Object.entries(resolvedResp?.content ?? {})) {
            if (!isPlainObject(mediaObj?.schema)) {
              violations.push(`paths.${routePath}.${method}.responses.${statusCode}.${mediaType}: missing schema`);
            } else {
              auditSchemaNode(
                mediaObj.schema,
                `paths.${routePath}.${method}.responses.${statusCode}.${mediaType}.schema`,
                openApiDoc,
                violations
              );
            }
          }
          for (const [hdrName, hdrObj] of Object.entries(resolvedResp?.headers ?? {})) {
            if (isPlainObject(hdrObj?.schema)) {
              auditSchemaNode(
                hdrObj.schema,
                `paths.${routePath}.${method}.responses.${statusCode}.headers.${hdrName}.schema`,
                openApiDoc,
                violations
              );
            }
          }
        }
      }
    }

    for (const reqOp of REQUIRED_RECORD_OPERATIONS) {
      const opLabel = `${reqOp.method.toUpperCase()} ${reqOp.path}`;
      const pathItem = paths[reqOp.path];
      const op = pathItem?.[reqOp.method];
      if (!isPlainObject(op)) {
        violations.push(`Missing required operation: ${opLabel}`);
        continue;
      }
      checkedOperations.push(opLabel);
      const responses = op.responses ?? {};
      const matchedStatus = reqOp.successStatuses.find((code) => isPlainObject(responses[code]));
      if (!matchedStatus) {
        violations.push(`${opLabel}: missing expected success response (${reqOp.successStatuses.join(' or ')})`);
        continue;
      }
      if (reqOp.requireBodySchema) {
        const respObj = responses[matchedStatus].$ref
          ? resolveLocalRef(openApiDoc, responses[matchedStatus].$ref)
          : responses[matchedStatus];
        const jsonSchema = respObj?.content?.['application/json']?.schema;
        if (!isPlainObject(jsonSchema)) {
          violations.push(`${opLabel}: response ${matchedStatus} missing application/json schema`);
        }
      }
    }
  }

  return {
    ok: violations.length === 0,
    violations,
    checkedOperations,
    schemaCount: isPlainObject(schemas) ? Object.keys(schemas).length : 0
  };
}

export function assertOpenApiZeroAny(openApiDoc, label = 'OpenAPI document') {
  const result = auditOpenApiZeroAny(openApiDoc);
  if (!result.ok) {
    throw new Error(`${label} failed Zero-any OpenAPI audit:\n - ${result.violations.join('\n - ')}`);
  }
  return result;
}
