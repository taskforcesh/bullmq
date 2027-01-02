--[[
  Functions to remove jobs by max count.
  Removes the oldest jobs first, at most maxLimit per call, so that a large
  backlog is trimmed over several calls instead of blocking Redis in one.
]]

-- Includes
--- @include "removeJob"

local function removeJobsByMaxCount(maxCount, targetSet, prefix, maxLimit)
  local toRemove = math.min(rcall("ZCARD", targetSet) - maxCount, maxLimit)
  if toRemove > 0 then
    local jobIds = rcall("ZRANGE", targetSet, 0, toRemove - 1)
    for i, jobId in ipairs(jobIds) do
      removeJob(jobId, false, prefix, false --[[remove debounce key]])
    end
    rcall("ZREMRANGEBYRANK", targetSet, 0, toRemove - 1)
  end
end
