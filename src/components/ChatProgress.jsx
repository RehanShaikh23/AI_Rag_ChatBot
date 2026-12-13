import ChatBotLogo from './ChatBotLogo';

/**
 * Transparent, privacy-safe AI activity indicator.
 * Shows current processing stage, web research status, source count,
 * completed action summaries, and concise approach — never internal chain of thought.
 */
export default function ChatProgress({ progress, webSearchEnabled, isStreamingTokens }) {
  const stageLabel =
    progress?.label ||
    (webSearchEnabled ? 'Understanding your search query' : 'Understanding your question');
  const webRunning = Boolean(progress?.webResearchRunning);
  const sourcesCount =
    typeof progress?.sourcesCount === 'number' ? progress.sourcesCount : null;
  const completedActions = Array.isArray(progress?.completedActions)
    ? progress.completedActions
    : [];
  const approach = progress?.approach || null;
  const detail = progress?.detail || null;

  return (
    <div
      className={`chat-progress${isStreamingTokens ? ' chat-progress--compact' : ''}`}
      role="status"
      aria-live="polite"
    >
      {!isStreamingTokens && (
        <div className="message-avatar bot-avatar">
          <ChatBotLogo size={32} className="bot-avatar-img" animated />
        </div>
      )}

      <div className="chat-progress-body">
        {!isStreamingTokens && <span className="message-sender">AI ChatBot</span>}

        <div className={`chat-progress-card${webRunning ? ' is-researching' : ''}`}>
          <div className="chat-progress-header">
            <span
              className={`material-symbols-outlined chat-progress-icon${webRunning ? ' pulse' : ' spinning'}`}
            >
              {webRunning ? 'travel_explore' : 'progress_activity'}
            </span>
            <span className="chat-progress-stage">{stageLabel}</span>

            {webRunning && (
              <span className="chat-progress-badge researching">Web research running</span>
            )}
            {!webRunning && sourcesCount !== null && sourcesCount > 0 && (
              <span className="chat-progress-badge sources">
                {sourcesCount} {sourcesCount === 1 ? 'source' : 'sources'} retrieved
              </span>
            )}
          </div>

          {detail && <p className="chat-progress-detail">{detail}</p>}

          {approach && !isStreamingTokens && (
            <p className="chat-progress-approach">{approach}</p>
          )}

          {completedActions.length > 0 && !isStreamingTokens && (
            <ul className="chat-progress-actions">
              {completedActions.map((action, idx) => (
                <li key={`${action}-${idx}`} className="chat-progress-action-item">
                  <span className="material-symbols-outlined">check_circle</span>
                  <span>{action}</span>
                </li>
              ))}
            </ul>
          )}
        </div>
      </div>
    </div>
  );
}
