import type { Operation } from '../api/types';

export type ExampleLanguage = 'http' | 'python' | 'typescript';

export function gatewayAddress(value: string) {
  try {
    const url = new URL(value.trim());
    if (
      !['http:', 'https:'].includes(url.protocol) ||
      url.username ||
      url.password ||
      url.search ||
      url.hash
    )
      return '';
    return url.toString().replace(/\/+$/, '');
  } catch {
    return '';
  }
}

const shellQuote = (value: string) => "'" + value.replaceAll("'", "'\\''") + "'";

export function callExample(
  operation: Operation,
  parameters: unknown,
  language: ExampleLanguage,
  address: string,
) {
  const base = gatewayAddress(address);
  if (!base) return '';
  const params = structuredClone(parameters);
  const record =
    params && typeof params === 'object' && !Array.isArray(params)
      ? (params as Record<string, unknown>)
      : undefined;
  if (operation.transport === 'raw_binary') {
    const sample: Record<string, unknown> = typeof record?.filename === 'string' && record.filename
      ? record
      : { filename: 'file.bin', folder: 'uploads' };
    const filename = String(sample.filename);
    const file = JSON.stringify(filename);
    const query = new URLSearchParams({ filename });
    for (const name of ['folder', 'key', 'bucket']) {
      const value = sample[name];
      if (typeof value === 'string') query.set(name, value);
    }
    const options = [...query.entries()].slice(1);
    if (language === 'python') {
      const args = options.map(([name, value]) => ', ' + name + '=' + JSON.stringify(value)).join('');
      return `import os\nfrom cyt_gateway import Gateway\n\ngateway = Gateway(${JSON.stringify(base)}, os.environ['CYT_API_KEY'])\nresult = gateway.upload_file(${file}${args})\nprint(result)`;
    }
    if (language === 'typescript') {
      const args = options.map(([name, value]) => ', ' + name + ': ' + JSON.stringify(value)).join('');
      return `import { createReadStream, statSync } from 'node:fs';\nimport { Readable } from 'node:stream';\nimport { Gateway } from './sdk/typescript/index';\n\nconst gateway = new Gateway(${JSON.stringify(base)}, process.env.CYT_API_KEY!);\nconst stream = Readable.toWeb(createReadStream(${file})) as ReadableStream<Uint8Array>;\nconst result = await gateway.uploadFile(stream, {filename: ${file}, contentLength: statSync(${file}).size${args}});`;
    }
    return `curl --request PUT ${shellQuote(base + operation.path + '?' + query)} --header "Authorization: Bearer \${CYT_API_KEY}" --header 'Content-Type: application/octet-stream' --data-binary ${shellQuote('@' + filename)}`;
  }
  const required = operation.tags?.includes('idempotency_required');
  if (required && record && 'request_id' in record && !record.request_id)
    record.request_id = '<稳定业务请求号>';
  const requestId = String(record?.request_id || '<稳定业务请求号>');
  const body = JSON.stringify(params, null, 2);
  if (language === 'python')
    return `import json\nimport os\nfrom cyt_gateway import Gateway\n\ngateway = Gateway(${JSON.stringify(base)}, os.environ['CYT_API_KEY'])\nparams = json.loads(${JSON.stringify(JSON.stringify(params))})\nresult = gateway.call(${JSON.stringify(operation.key)}, params${required ? `, request_id=${JSON.stringify(requestId)}` : ''})\nprint(result)  # SDK 返回 data；HTTP 响应另有 ok / meta`;
  if (language === 'typescript')
    return `import { Gateway } from './sdk/typescript/index';\n\nconst gateway = new Gateway(${JSON.stringify(base)}, process.env.CYT_API_KEY!);\nconst params = ${body};\nconst result = await gateway.call(${JSON.stringify(operation.key)}, params${required ? `, ${JSON.stringify(requestId)}` : ''});\nconsole.log(result); // SDK 返回 data；HTTP 响应另有 ok / meta`;
  return `curl -X POST ${shellQuote(base + operation.path)} \\\n  -H "Authorization: Bearer \${CYT_API_KEY}" \\\n  -H 'Content-Type: application/json'${required ? ` \\\n  -H ${shellQuote('Idempotency-Key: ' + requestId)}` : ''} \\\n  -d ${shellQuote(body)}`;
}
