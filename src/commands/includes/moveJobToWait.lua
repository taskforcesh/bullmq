--[[
  Function to move job to wait to be picked up by a waiting worker.
]]

-- Includes
--- @include "addJobInTargetList"
--- @include "isQueuePausedOrMaxed"
--- @include "pushBackJobWithPriority"

local function moveJobToWait(metaKey, activeKey, waitKey, prioritizedKey, markerKey, eventStreamKey,
  jobId, priority, pushCmd)
  local isPausedOrMaxed = isQueuePausedOrMaxed(metaKey, activeKey)
  if priority > 0 then
    pushBackJobWithPriority(prioritizedKey, priority, jobId)
    addBaseMarkerIfNeeded(markerKey, isPausedOrMaxed)
  else
    addJobInTargetList(waitKey, markerKey, pushCmd, isPausedOrMaxed, jobId)
  end

  rcall("XADD", eventStreamKey, "*", "event", "waiting", "jobId", jobId, 'prev', 'active')
end
