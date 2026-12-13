/* ============================================================
   Chat API — Send messages, stream responses + progress, get history
   ============================================================ */

import { api, getToken, clearAuth, BASE_URL } from './client.js';

/**
 * Send a message and get a complete AI response.
 * @param {number|null} conversationId - null to auto-create
 * @param {string} message
 * @param {boolean} useRag
 * @param {number|null} activeDocumentId - scopes RAG to this document
 * @param {boolean} useWebSearch
 * @returns {Promise<ChatResponse>}
 */
export async function sendMessage(conversationId, message, useRag = true, activeDocumentId = null, useWebSearch = false) {
  return api.post('/chat', { conversationId, message, useRag, activeDocumentId, useWebSearch });
}

/**
 * Extract a human-readable error message from a failed HTTP response.
 */
async function readHttpErrorMessage(response) {
  const errorText = await response.text();
  if (!errorText) {
    return `Stream failed: ${response.status}`;
  }
  try {
    const parsed = JSON.parse(errorText);
    return parsed.message || parsed.error || errorText;
  } catch {
    return errorText;
  }
}

/**
 * Stream a response and real-time progress events via Server-Sent Events.
 * Supports both an options object `{ onProgress, onToken, onDone, onError, fetchImpl }`
 * and the legacy positional signature `(..., onToken, onDone, onError)`.
 *
 * @returns {function} abort - call to cancel the stream cleanly
 */
export function streamMessage(
  conversationId,
  message,
  useRag = true,
  activeDocumentId = null,
  useWebSearch = false,
  callbacksOrOnToken,
  legacyOnDone,
  legacyOnError
) {
  const callbacks =
    typeof callbacksOrOnToken === 'function'
      ? {
          onToken: callbacksOrOnToken,
          onDone: legacyOnDone,
          onError: legacyOnError,
        }
      : callbacksOrOnToken || {};

  const {
    onProgress,
    onToken,
    onDone,
    onError,
    fetchImpl = fetch,
  } = callbacks;

  const controller = new AbortController();
  let cancelled = false;
  let doneEmitted = false;
  let sawDoneMarker = false;
  let hasStreamStarted = false;
  let accumulatedText = '';

  // Safety timeout: if no data arrives in 120 seconds, treat as error
  let lastActivityTime = Date.now();
  const TIMEOUT_MS = 120_000;
  const timeoutCheck = setInterval(() => {
    if (Date.now() - lastActivityTime > TIMEOUT_MS && !doneEmitted && !cancelled) {
      clearInterval(timeoutCheck);
      controller.abort();
      const timeoutErr = new Error('Stream timeout — no data received');
      timeoutErr.hasStreamStarted = hasStreamStarted;
      timeoutErr.noRetry = true;
      onError?.(timeoutErr);
    }
  }, 5000);

  (async () => {
    try {
      const token = getToken();
      const headers = { 'Content-Type': 'application/json' };
      if (token) {
        headers['Authorization'] = `Bearer ${token}`;
      }

      const response = await fetchImpl(`${BASE_URL}/chat/stream`, {
        method: 'POST',
        headers,
        body: JSON.stringify({ conversationId, message, useRag, activeDocumentId, useWebSearch }),
        signal: controller.signal,
      });

      if (response.status === 401) {
        clearAuth();
        if (typeof window !== 'undefined') {
          window.dispatchEvent(new CustomEvent('auth:logout'));
        }
        const authErr = new Error('Session expired. Please log in again.');
        authErr.status = 401;
        authErr.noRetry = true;
        throw authErr;
      }

      if (!response.ok) {
        const msg = await readHttpErrorMessage(response);
        const httpErr = new Error(msg);
        httpErr.status = response.status;
        // Only allow sync fallback when streaming endpoint itself is absent (404/405)
        httpErr.noRetry = response.status !== 404 && response.status !== 405;
        throw httpErr;
      }

      if (!response.body) {
        throw new Error('Streaming response body is unavailable');
      }

      const reader = response.body.getReader();
      const decoder = new TextDecoder();
      let buffer = '';
      let currentEvent = 'message';

      const processLine = (rawLine) => {
        const line = rawLine.replace(/\r$/, '');

        if (line === '') {
          currentEvent = 'message';
          return;
        }

        if (line.startsWith('event:')) {
          currentEvent = line.slice(6).trim() || 'message';
          return;
        }

        let data;
        if (line.startsWith('data: ')) {
          data = line.slice(6);
        } else if (line.startsWith('data:')) {
          data = line.slice(5);
        } else {
          return;
        }

        hasStreamStarted = true;

        if (!data || data.trim() === '') return;

        if (currentEvent === 'progress') {
          try {
            const progressEvent = JSON.parse(data);
            if (!cancelled) {
              onProgress?.(progressEvent);
            }
          } catch {
            // Ignore malformed progress payload without corrupting chat text
          }
          return;
        }

        if (currentEvent === 'error') {
          let errMsg = 'Server encountered an error while generating the response';
          try {
            const errObj = JSON.parse(data);
            if (errObj?.message) {
              errMsg = errObj.message;
            }
          } catch {
            // keep default error message
          }
          const streamErr = new Error(errMsg);
          streamErr.hasStreamStarted = true;
          streamErr.noRetry = true;
          throw streamErr;
        }

        if (data === '[DONE]') {
          sawDoneMarker = true;
          return;
        }

        if (data === '[ERROR]') {
          const streamErr = new Error('Server encountered an error while generating the response');
          streamErr.hasStreamStarted = true;
          streamErr.noRetry = true;
          throw streamErr;
        }

        if (currentEvent === 'meta' || (data.startsWith('{') && data.includes('"conversationId"'))) {
          try {
            const meta = JSON.parse(data);
            meta.accumulatedText = accumulatedText;
            if (!doneEmitted && !cancelled) {
              doneEmitted = true;
              onDone?.(meta);
            }
            return;
          } catch {
            // Fall through to token handling if not valid JSON
          }
        }

        const tokenText = data.replace(/\\n/g, '\n');
        accumulatedText += tokenText;
        if (!cancelled) {
          onToken?.(tokenText);
        }
      };

      while (true) {
        const { done, value } = await reader.read();
        if (done) break;

        lastActivityTime = Date.now();
        buffer += decoder.decode(value, { stream: true });

        const lines = buffer.split('\n');
        buffer = lines.pop() || '';

        for (const line of lines) {
          processLine(line);
        }
      }

      // Flush remaining buffered line if present
      if (buffer.trim()) {
        processLine(buffer);
      }

      if (!doneEmitted && !cancelled) {
        if (sawDoneMarker) {
          doneEmitted = true;
          onDone?.({ accumulatedText });
        } else if (accumulatedText) {
          doneEmitted = true;
          onDone?.({ accumulatedText, interrupted: true });
        } else {
          const interruptedErr = new Error('Streaming connection was interrupted before a response arrived.');
          interruptedErr.hasStreamStarted = hasStreamStarted;
          interruptedErr.noRetry = true;
          onError?.(interruptedErr);
        }
      }
    } catch (err) {
      if (!cancelled && err.name !== 'AbortError') {
        if (err.hasStreamStarted === undefined) {
          err.hasStreamStarted = hasStreamStarted;
        }
        onError?.(err);
      }
    } finally {
      clearInterval(timeoutCheck);
    }
  })();

  return () => {
    cancelled = true;
    clearInterval(timeoutCheck);
    controller.abort();
  };
}

/**
 * Get all messages for a conversation.
 * @param {number} conversationId
 * @returns {Promise<ChatResponse[]>}
 */
export async function getMessages(conversationId) {
  return api.get(`/chat/${conversationId}/messages`);
}
