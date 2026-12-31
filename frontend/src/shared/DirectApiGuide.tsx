import { useState } from 'react';
import { example, optionsFor, setup, type Endpoint, type Language } from './directApi';
import { Select } from './Select';

function Snippet({ label, code }: { label: string; code: string }) {
  const [message, setMessage] = useState('');
  async function copy() {
    try { await navigator.clipboard.writeText(code); setMessage('Copied'); }
    catch { setMessage('Select the code below and copy it manually.'); }
  }
  return <div>
    <div className="cu-bar">
      <button className="cu-button" type="button" onClick={copy}>Copy {label}</button>
      <span role="status">{message}</span>
    </div>
    <pre tabIndex={0} aria-label={label}>{code}</pre>
  </div>;
}

function Choices<T extends string>({ label, items, value, select }: {
  label: string; items: readonly T[]; value: T; select: (value: T) => void;
}) {
  return <div className="setup-platform" role="group" aria-label={label}>
    {items.map(item => <button type="button" className="cu-button" key={item}
      aria-pressed={value === item} onClick={() => select(item)}>{item}</button>)}
  </div>;
}

// Accept permissions only. Opening the guide must never fetch, reveal or copy a credential.
export default function DirectApiGuide({ limits, admin = false }: {
  limits?: { allowedModels: string[]; maxOutputTokens: number } | null; admin?: boolean;
}) {
  const [shell, setShell] = useState(/Windows/i.test(navigator.userAgent) ? 'PowerShell' : 'Bash / Zsh');
  const [language, setLanguage] = useState<Language>('cURL');
  const [selected, setSelected] = useState('');
  const [preferred, setPreferred] = useState<Endpoint>('responses');
  const windows = shell === 'PowerShell';
  const models = optionsFor(limits?.allowedModels ?? [], admin);
  const endpoint = models[preferred].length ? preferred : models.responses.length ? 'responses' : 'embeddings';
  const choices = models[endpoint];
  const model = choices.includes(selected) ? selected : choices[0];
  const base = `${location.origin}/gateway/api/v1`;
  const command = setup(base, windows);
  const code = model && limits && example(language, endpoint, model, limits.maxOutputTokens, windows);

  return <div className="connection-setup direct-guide">
    <h3>1. Connect and check access</h3>
    <p>Run this in a terminal. Paste your Direct API key at the hidden prompt. The command sets
      {' '}<code>DIRECT_API_KEY</code> and <code>DIRECT_API_BASE</code> for this session and calls
      {' '}<code>GET /models</code> without sending a prompt.</p>
    <Choices label="Shell" items={['Bash / Zsh', 'PowerShell']} value={shell} select={setShell} />
    <Snippet key={command} code={command} label="setup" />
    <p>A JSON list confirms access. Keep your key out of browser code, repositories and chat.</p>
    {code ? <>
      <h3>2. Make a request</h3>
      <p>Use the same terminal. Requests use the paid API budget. Administrators can view recorded requests and responses.</p>
      <div className="setup-platform" role="group" aria-label="Endpoint">
        {(['responses', 'embeddings'] as const).filter(item => models[item].length).map(item =>
          <button type="button" key={item} className="cu-button" aria-pressed={endpoint === item}
            onClick={() => setPreferred(item)}>POST /{item}</button>)}
      </div>
      {choices.length > 1
        ? <Select label="Model" value={model} onChange={setSelected} items={choices.map(value => ({ value, label: value }))} />
        : <p>Model <code>{model}</code></p>}
      <Choices<Language> label="Language" items={['cURL', 'Python', 'JavaScript']} value={language} select={setLanguage} />
      {language === 'Python' && <p>Install with <code>python -m pip install -U openai</code>, then run the example as a Python script.</p>}
      {language === 'JavaScript' && <p>Run <code>npm install openai</code>, save as <code>example.mjs</code> and run <code>node example.mjs</code>.</p>}
      <Snippet key={code} code={code} label="example" />
      {endpoint === 'responses'
        ? <p>Expect a short greeting. Send a plain text input on every call. Streaming is supported. Chat Completions, tools, attachments and stored conversations are unavailable.</p>
        : <p>Send text or an array of text strings. cURL returns the vector in <code>data[0].embedding</code>. The SDK examples print its length.</p>}
      {admin && !models.embeddings.length && <p>Embeddings require a key with the embedding model selected.</p>}
    </> : <p>No supported model is listed. Check the key’s permissions before sending a request.</p>}
    <details><summary>Troubleshoot a request</summary>
      <ul>
        <li><strong>400</strong> Check the model, input and supported fields.</li>
        <li><strong>401</strong> Check that the key is active and repeat setup in this terminal.</li>
        <li><strong>404</strong> Use <code>{base}</code> as the base URL, with no extra <code>/v1</code>.</li>
        <li><strong>429</strong> Check the weekly budget and rate limit. Follow Retry-After if present.</li>
        <li><strong>502 or 503</strong> Check service availability. A retry may incur another charge.</li>
      </ul>
    </details>
  </div>;
}
