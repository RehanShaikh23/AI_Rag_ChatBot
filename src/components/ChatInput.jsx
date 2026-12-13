import { useRef, useEffect, useCallback } from 'react';

export default function ChatInput({
  value,
  onChange,
  onSend,
  onStop,
  onFileUpload,
  placeholder,
  variant, // 'landing' | 'footer'
  disabled = false,
  isGenerating = false,
  webSearchEnabled = false,
  onToggleWebSearch,
}) {
  const textareaRef = useRef(null);
  const fileInputRef = useRef(null);

  // Auto-resize for footer variant
  useEffect(() => {
    if (variant === 'footer' && textareaRef.current) {
      const el = textareaRef.current;
      el.style.height = 'auto';
      el.style.height = Math.min(el.scrollHeight, 128) + 'px';
    }
  }, [value, variant]);

  const handleKeyDown = (e) => {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      if (!disabled && !isGenerating) onSend();
    }
  };

  const handleFileClick = useCallback(() => {
    fileInputRef.current?.click();
  }, []);

  const handleFileChange = useCallback((e) => {
    const file = e.target.files?.[0];
    if (file && onFileUpload) {
      onFileUpload(file);
    }
    // Reset input for same-file re-upload
    e.target.value = '';
  }, [onFileUpload]);

  // Hidden file input for RAG document upload
  const fileInput = (
    <input
      ref={fileInputRef}
      type="file"
      accept=".pdf,.txt,.md,.docx,.doc,.csv"
      style={{ display: 'none' }}
      onChange={handleFileChange}
    />
  );

  const webSearchToggle = (
    <button
      type="button"
      className={`web-search-toggle${webSearchEnabled ? ' active' : ''}`}
      onClick={onToggleWebSearch}
      disabled={disabled || isGenerating}
      aria-pressed={webSearchEnabled}
      aria-label="Web Search"
      title={
        webSearchEnabled
          ? 'Web Search is enabled — uses TinyFish to research live websites'
          : 'Enable Web Search — uses TinyFish to research live websites'
      }
    >
      <span className="material-symbols-outlined">travel_explore</span>
      <span className="web-search-toggle-label">Web Search</span>
    </button>
  );

  const actionButton = isGenerating ? (
    <button
      type="button"
      className="btn-stop"
      aria-label="Stop generating"
      title="Stop generating"
      onClick={onStop}
    >
      <span className="material-symbols-outlined">stop</span>
    </button>
  ) : (
    <button
      type="button"
      className="btn-send"
      aria-label="Send message"
      onClick={onSend}
      disabled={disabled}
    >
      <span className="material-symbols-outlined">arrow_upward</span>
    </button>
  );

  if (variant === 'landing') {
    return (
      <div className={`chat-input-landing${disabled || isGenerating ? ' chat-input-busy' : ''}`}>
        {fileInput}
        <textarea
          ref={textareaRef}
          value={value}
          onChange={(e) => onChange(e.target.value)}
          onKeyDown={handleKeyDown}
          placeholder={
            webSearchEnabled
              ? 'Ask anything — Web Search will research live sources...'
              : placeholder
          }
          rows={2}
          disabled={disabled || isGenerating}
          aria-label="Type your message"
        />
        <div className="chat-input-actions">
          <div className="chat-input-tools">
            <button
              type="button"
              className="btn-icon"
              aria-label="Upload a document for RAG"
              onClick={handleFileClick}
              disabled={disabled || isGenerating}
            >
              <span className="material-symbols-outlined">attach_file</span>
            </button>
            {webSearchToggle}
          </div>
          {actionButton}
        </div>
      </div>
    );
  }

  // Footer variant
  return (
    <div className="chat-input-footer">
      {fileInput}
      <div className="chat-input-footer-inner">
        <div className={`chat-input-bar${disabled || isGenerating ? ' chat-input-busy' : ''}`}>
          <button
            type="button"
            className="btn-icon"
            aria-label="Upload a document for RAG"
            onClick={handleFileClick}
            disabled={disabled || isGenerating}
          >
            <span className="material-symbols-outlined">attach_file</span>
          </button>
          {webSearchToggle}
          <textarea
            ref={textareaRef}
            value={value}
            onChange={(e) => onChange(e.target.value)}
            onKeyDown={handleKeyDown}
            placeholder={
              isGenerating
                ? 'AI is responding...'
                : webSearchEnabled
                  ? 'Ask with Web Search enabled...'
                  : placeholder
            }
            rows={1}
            disabled={disabled || isGenerating}
            aria-label="Type your reply"
          />
          {actionButton}
        </div>
        <div className="chat-input-disclaimer">
          AI can make mistakes. Please verify important information.
        </div>
      </div>
    </div>
  );
}
