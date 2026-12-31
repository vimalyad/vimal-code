export const embeddingModel = 'text-embedding-3-small';
export type Language = 'cURL' | 'Python' | 'JavaScript';
export type Endpoint = 'responses' | 'embeddings';

export function optionsFor(allowed: string[], admin: boolean) {
  return {
    responses: allowed.filter(model => !model.includes('embedding') && /^[a-zA-Z0-9._:/-]+$/.test(model)),
    embeddings: !admin || allowed.includes(embeddingModel) ? [embeddingModel] : [],
  };
}

export function setup(base: string, windows: boolean) {
  return windows
    ? `$env:DIRECT_API_BASE = '${base}'
$env:DIRECT_API_KEY = [System.Net.NetworkCredential]::new('', (Read-Host 'Direct API key' -AsSecureString)).Password
Invoke-RestMethod "$env:DIRECT_API_BASE/models" -Headers @{Authorization = "Bearer $env:DIRECT_API_KEY"}`
    : `export DIRECT_API_BASE='${base}'
printf 'Direct API key: ' && read -rs DIRECT_API_KEY </dev/tty && export DIRECT_API_KEY && printf '\\n' &&
curl -sS "$DIRECT_API_BASE/models" -H "Authorization: Bearer $DIRECT_API_KEY"`;
}

export function example(language: Language, endpoint: Endpoint, model: string, limit: number, windows: boolean) {
  const text = endpoint === 'responses';
  const body = text
    ? { model, input: 'Write a one-line greeting.', max_output_tokens: Math.min(limit, 512), store: false }
    : { model, input: 'A quiet morning', encoding_format: 'float' };
  const json = JSON.stringify(body, null, 2);
  if (language === 'cURL') {
    if (windows) return `'${JSON.stringify(body)}' | curl.exe -sS "$env:DIRECT_API_BASE/${endpoint}" -H "Authorization: Bearer $env:DIRECT_API_KEY" -H "Content-Type: application/json" --data-binary "@-"`;
    return `curl -sS "$DIRECT_API_BASE/${endpoint}" \\
  -H "Authorization: Bearer $DIRECT_API_KEY" \\
  -H "Content-Type: application/json" \\
  -d '${json}'`;
  }
  if (language === 'Python') {
    const args = Object.entries(body).map(([k, v]) => `    ${k}=${v === false ? 'False' : JSON.stringify(v)},`).join('\n');
    return `import os
from openai import OpenAI

client = OpenAI(
    api_key=os.environ["DIRECT_API_KEY"],
    base_url=os.environ["DIRECT_API_BASE"],
)
result = client.${endpoint}.create(
${args}
)
print(${text ? 'result.output_text' : 'len(result.data[0].embedding)'})`;
  }
  return `import OpenAI from "openai";

const client = new OpenAI({
  apiKey: process.env.DIRECT_API_KEY,
  baseURL: process.env.DIRECT_API_BASE,
});
const result = await client.${endpoint}.create(${json});
console.log(${text ? 'result.output_text' : 'result.data[0].embedding.length'});`;
}
