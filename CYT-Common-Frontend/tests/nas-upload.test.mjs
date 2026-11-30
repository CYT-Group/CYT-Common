import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';
import { callExample } from '../src/utils/documentation.ts';

const upload = {
  key: 'nas.objects.upload',
  path: '/integrations/nas/objects/upload',
  transport: 'raw_binary',
  http_method: 'PUT',
  tags: ['write', 'danger', 'raw_binary'],
};
const requestExample = { filename: 'orders.csv', folder: 'reports/2026-11' };

test('upload examples use binary PUT and dedicated backend SDK methods', () => {
  const http = callExample(upload, requestExample, 'http', 'https://gateway.example/api');
  assert.match(http, /--request PUT/);
  assert.match(http, /filename=orders\.csv&folder=reports%2F2026-11/);
  assert.match(http, /--data-binary '@orders\.csv'/);
  assert.doesNotMatch(http, /application\/json|POST|Idempotency/);
  assert.match(
    callExample(upload, requestExample, 'python', 'https://gateway.example'),
    /upload_file\("orders\.csv", folder="reports\/2026-11"\)/,
  );
  assert.match(
    callExample(upload, requestExample, 'typescript', 'https://gateway.example'),
    /uploadFile\(stream, \{filename: "orders\.csv".*folder: "reports\/2026-11"/,
  );
});

test('offline guide executes PUT binary examples and query parameter rendering', () => {
  const html = readFileSync(
    new URL(
      '../../CYT-Common-API/src/main/resources/templates/integration-guide.html',
      import.meta.url,
    ),
    'utf8',
  );
  const script = html.match(/<script>\s*([\s\S]*?)<\/script>/)[1];
  const elements = new Map();
  const element = () => ({
    value: '',
    textContent: '',
    disabled: false,
    dataset: {},
    classList: { toggle() {} },
    append() {},
    replaceChildren() {},
    addEventListener() {},
    setAttribute() {},
  });
  const spec = {
    info: { title: 'Upload' },
    paths: {
      [upload.path]: {
        put: {
          'x-cyt-operation': upload.key,
          'x-cyt-transport': 'raw_binary',
          'x-cyt-request-example': requestExample,
          parameters: [
            { name: 'filename', in: 'query', required: true, schema: { type: 'string' } },
          ],
          requestBody: {
            content: {
              'application/octet-stream': { schema: { type: 'string', format: 'binary' } },
            },
          },
          responses: {},
        },
      },
    },
  };
  const byId = (id) => {
    if (!elements.has(id)) elements.set(id, element());
    return elements.get(id);
  };
  byId('openapi-data').textContent = JSON.stringify(spec);
  byId('address').value = 'https://gateway.example';
  const context = vm.createContext({
    URL,
    URLSearchParams,
    structuredClone,
    document: { getElementById: byId, createElement: element },
    navigator: { clipboard: { writeText: async () => {} } },
    setTimeout,
  });
  vm.runInContext(script, context);
  assert.equal(byId('endpoint').textContent, 'PUT ' + upload.path);
  assert.match(byId('schema').textContent, /filename/);
  assert.match(byId('sample').textContent, /--request PUT/);
  assert.match(byId('sample').textContent, /filename=orders\.csv&folder=reports%2F2026-11/);
  byId('language').value = 'python';
  vm.runInContext('renderSample()', context);
  assert.match(byId('sample').textContent, /upload_file\("orders\.csv", folder="reports\/2026-11"\)/);
  byId('language').value = 'typescript';
  vm.runInContext('renderSample()', context);
  assert.match(byId('sample').textContent, /uploadFile\(stream, \{filename: "orders\.csv".*folder: "reports\/2026-11"/);
});
