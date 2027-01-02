
--[[
  Removes a job scheduler and its next scheduled job.
  Input:
    KEYS[1] job schedulers key
    KEYS[2] delayed jobs key
    KEYS[3] wait key
    KEYS[4] paused key
    KEYS[5] meta key
    KEYS[6] prioritized key
    KEYS[7] events key

    ARGV[1] job scheduler id
    ARGV[2] prefix key

  Output:
    0 - OK
    1 - Missing repeat job

  Events:
    'removed'
]]
local rcall = redis.call

-- Includes
--- @include "includes/isQueuePaused"
--- @include "includes/removeJobKeys"

local jobSchedulerId = ARGV[1]
local prefix = ARGV[2]

local millis = rcall("ZSCORE", KEYS[1], jobSchedulerId)

if millis then
  -- Delete next programmed job, wherever it currently sits. It may
  -- already have left the delayed set, for example when the first
  -- iteration goes straight to wait or prioritized. An iteration
  -- that is already active is left untouched so it can finish.
  local jobId = "repeat:" .. jobSchedulerId .. ":" .. millis
  local prev = nil

  if rcall("ZREM", KEYS[2], jobId) == 1 then
    prev = "delayed"
  elseif rcall("ZREM", KEYS[6], jobId) == 1 then
    prev = "prioritized"
  else
    local pausedOrWaitKey = KEYS[3]
    local pausedOrWaitState = "waiting"
    if isQueuePaused(KEYS[5]) then
      pausedOrWaitKey = KEYS[4]
      pausedOrWaitState = "paused"
    end

    if rcall("LREM", pausedOrWaitKey, 1, jobId) > 0 then
      prev = pausedOrWaitState
    elseif pausedOrWaitKey == KEYS[4] and rcall("LREM", KEYS[3], 1, jobId) > 0 then
      -- The iteration can sit in wait even while the queue is paused,
      -- for example when it was added before the queue was paused.
      prev = "waiting"
    end
  end

  if prev then
    removeJobKeys(prefix .. jobId)
    rcall("XADD", KEYS[7], "*", "event", "removed", "jobId", jobId, "prev", prev)
  end
end

if(rcall("ZREM", KEYS[1], jobSchedulerId) == 1) then
  rcall("DEL", KEYS[1] .. ":" .. jobSchedulerId)
  return 0
end

return 1
