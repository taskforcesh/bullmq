--[[
  Function to move a retried child back to its parent's dependencies.
  This does not move a parent that has already left waiting-children back to that state,
  unless it only left because of the deferred failure of its children.
]]

-- Includes
--- @include "destructureJobKey"

-- Check if a failed child with continueParentOnFailure has already released the parent.
local function hasContinueParentFailure(parentKey)
  for _, childKey in ipairs(rcall("HKEYS", parentKey .. ":failed")) do
    local rawParentData = rcall("HGET", childKey, "parent")
    if rawParentData and cjson.decode(rawParentData)["cpof"] then
      return true
    end
  end
  return false
end

--[[
  Revert the deferred failure of a parent when none of its children is failing it anymore.
  If the parent has not been picked up by a worker yet, it must go back to
  waiting-children in the same step, otherwise it would be processed before
  the retried child finishes. The exception is a parent that would have left
  waiting-children anyway because of continueParentOnFailure.
  An active parent stays active as its lock is owned by a worker, and a failed
  parent is not revived.
]]
local function revertParentDeferredFailureIfNeeded(parentKey)
  if rcall("ZCARD", parentKey .. ":unsuccessful") ~= 0 then
    return
  end

  -- "defa" is also used for jobs that stalled too many times, that one must be kept.
  local parentAttributes = rcall("HMGET", parentKey, "defa", "timestamp")
  local deferredFailure = parentAttributes[1]
  if not deferredFailure or string.sub(deferredFailure, 1, 6) ~= "child " then
    return
  end

  rcall("HDEL", parentKey, "defa")

  if hasContinueParentFailure(parentKey) then
    return
  end

  local parentId = getJobIdFromKey(parentKey)
  local parentPrefix = getJobKeyPrefix(parentKey, parentId)

  local prevState
  if rcall("ZREM", parentPrefix .. "prioritized", parentId) == 1 then
    prevState = "prioritized"
  elseif rcall("ZREM", parentPrefix .. "delayed", parentId) == 1 then
    prevState = "delayed"
  elseif rcall("LREM", parentPrefix .. "wait", -1, parentId) > 0 then
    prevState = "waiting"
  end

  if prevState then
    -- Same score as when the parent was added
    rcall("ZADD", parentPrefix .. "waiting-children", tonumber(parentAttributes[2]) or 0, parentId)
    rcall("XADD", parentPrefix .. "events", "*", "event", "waiting-children", "jobId", parentId,
      "prev", prevState)
  end
end

local function moveChildBackToParentDependencies(jobKey, prevState)
  local parentKey = rcall("HGET", jobKey, "parentKey")

  if parentKey and rcall("EXISTS", parentKey) == 1 then
    if prevState == "failed" then
      if rcall("ZREM", parentKey .. ":unsuccessful", jobKey) == 1 then
        rcall("SADD", parentKey .. ":dependencies", jobKey)
        revertParentDeferredFailureIfNeeded(parentKey)
      elseif rcall("HDEL", parentKey .. ":failed", jobKey) == 1 then
        rcall("SADD", parentKey .. ":dependencies", jobKey)
      end
    else
      if rcall("HDEL", parentKey .. ":processed", jobKey) == 1 then
        rcall("SADD", parentKey .. ":dependencies", jobKey)
      end
    end
  end
end
