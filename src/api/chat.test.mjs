import test from 'node:test';
import assert from 'node:assert/strict';

// Minimal browser globals for importing client.js / chat.js in Node
const storage = new Map();
globalThis.localStorage = {
  getItem: (k) => (storage.has(k) ? storage.get(k) : null),
  setItem: (k, v) => storage.set(k, String(v)),
  removeItem: (k) => storage.delete(k),
};
globalThis.window = {
  dispatchEvent: () => {},
};
globalThis.CustomEvent = class CustomEvent {
  constructor(type) {
    this.type = type;
  }
};

const { streamMessage } = await import('./chat.js');

function createSseResponse(chunks, status = 200) {
  const encoder = new TextEncoder();
  const stream = new ReadableStream({
    start(controller) {
      for (const chunk of chunks) {
        controller.enqueue(encoder.encode(chunk));
      }
      controller.close();
    },
  });
  return {
    ok: status >= 200 && status < 300,
    status,
    body: stream,
    text: async () => '',
  };
}

test('streamMessage parses progress events, tokens, and webSources metadata without polluting text', async () => {
  const events = [];
  let text = '';
  let doneMeta = null;

  const mockFetch = async (_url, options) => {
    const body = JSON.parse(options.body);
    assert.equal(body.useWebSearch, true);
    return createSseResponse([
      'event: progress\ndata: {"stage":"STARTING_RESEARCH","label":"Starting web research","webResearchRunning":true}\n\n',
      'event: progress\ndata: {"stage":"REVIEWING_SOURCES","label":"Reviewing retrieved sources","webResearchRunning":false,"sourcesCount":2}\n\n',
      'data: Hello \n\n',
      'data: world!\\nNext line\n\n',
      'data: [DONE]\n\n',
      'event: meta\ndata: {"conversationId":77,"webSearchUsed":true,"webSources":[{"title":"Example","url":"https://example.com"}]}\n\n',
    ]);
  };

  await new Promise((resolve, reject) => {
    streamMessage(null, 'Test query', true, null, true, {
      fetchImpl: mockFetch,
      onProgress: (ev) => events.push(ev),
      onToken: (t) => {
        text += t;
      },
      onDone: (meta) => {
        doneMeta = meta;
        resolve();
      },
      onError: reject,
    });
  });

  assert.equal(events.length, 2);
  assert.equal(events[0].stage, 'STARTING_RESEARCH');
  assert.equal(events[0].webResearchRunning, true);
  assert.equal(events[1].sourcesCount, 2);
  assert.equal(text, 'Hello world!\nNext line');
  assert.equal(doneMeta.conversationId, 77);
  assert.equal(doneMeta.webSearchUsed, true);
  assert.equal(doneMeta.webSources.length, 1);
});

test('streamMessage marks server stream errors as noRetry so duplicate API calls are avoided', async () => {
  const mockFetch = async () =>
    createSseResponse([
      'event: progress\ndata: {"stage":"UNDERSTANDING_QUERY","label":"Understanding your question"}\n\n',
      'event: error\ndata: {"type":"error","message":"Upstream error"}\n\n',
      'data: [ERROR]\n\n',
    ]);

  const err = await new Promise((resolve) => {
    streamMessage(null, 'Hello', true, null, false, {
      fetchImpl: mockFetch,
      onProgress: () => {},
      onToken: () => {},
      onDone: () => resolve(null),
      onError: (e) => resolve(e),
    });
  });

  assert.ok(err);
  assert.equal(err.message, 'Upstream error');
  assert.equal(err.noRetry, true);
  assert.equal(err.hasStreamStarted, true);
});

test('streamMessage marks interrupted partial streams without losing received text', async () => {
  const mockFetch = async () =>
    createSseResponse([
      'data: Partial answer\n\n',
    ]);

  const doneMeta = await new Promise((resolve, reject) => {
    streamMessage(null, 'Hello', true, null, false, {
      fetchImpl: mockFetch,
      onToken: () => {},
      onDone: (meta) => resolve(meta),
      onError: reject,
    });
  });

  assert.equal(doneMeta.accumulatedText, 'Partial answer');
  assert.equal(doneMeta.interrupted, true);
});
