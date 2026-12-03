ALTER TABLE ai_providers ADD COLUMN maxConcurrentRequests INTEGER NOT NULL DEFAULT 0;
ALTER TABLE agent_messages ADD COLUMN ttfbMillis INTEGER;
ALTER TABLE agent_messages ADD COLUMN generationWindowMillis INTEGER;
