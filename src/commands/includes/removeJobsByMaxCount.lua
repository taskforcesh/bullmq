--[[
  Functions to remove jobs by max count.
]]

-- Includes
--- @include "removeJob"

local function removeJobsByMaxCount(maxCount, targetSet, prefix, maxLimit)
  if maxLimit ~= nil and maxLimit <= 0 then
    return 0
  end

  local total = rcall("ZCARD", targetSet)
  if total <= maxCount then
    return 0
  end

  local excess = total - maxCount
  local toRemove = excess
  if maxLimit ~= nil and maxLimit < excess then
    toRemove = maxLimit
  end

  local jobIds = rcall("ZRANGE", targetSet, 0, toRemove - 1)
  for i, jobId in ipairs(jobIds) do
    removeJob(jobId, false, prefix, false --[[remove debounce key]])
  end
  if #jobIds > 0 then
    rcall("ZREMRANGEBYRANK", targetSet, 0, #jobIds - 1)
  end
  return #jobIds
end
