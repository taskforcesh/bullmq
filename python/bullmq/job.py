from __future__ import annotations
from typing import List, Any, Optional, TYPE_CHECKING
from bullmq.custom_errors import UnrecoverableError
from bullmq.backoffs import Backoffs
if TYPE_CHECKING:
    from bullmq.queue import Queue
from bullmq.types import JobOptions
from bullmq.utils import get_parent_key, parse_json_string_values

import json
import time
import traceback


optsDecodeMap = {
    'fpof': 'failParentOnFailure',
    'cpof': 'continueParentOnFailure',
    'idof': 'ignoreDependencyOnFailure',
    'rdof': 'removeDependencyOnFailure',
    'kl': 'keepLogs',
    'de': 'deduplication',
}

optsEncodeMap = {v: k for k, v in optsDecodeMap.items()}


class Job:
    """
    This class represents a Job in the queue. Normally job are implicitly created when
    you add a job to the queue with methods such as Queue.addJob( ... )

    A Job instance is also passed to the Worker's process function.
    """

    def __init__(self, queue: Queue, name: str, data: Any, opts: JobOptions = {}, job_id: Optional[str] = None):
        self.name = name
        self.id = opts.get("jobId", None) or job_id
        self.progress = 0
        self.timestamp = opts.get("timestamp", round(time.time() * 1000))
        final_opts = {"attempts": 0, "delay": 0}
        final_opts.update(opts or {})
        final_opts.update({"backoff": Backoffs.normalize(opts.get('backoff'))})
        self.discarded = False
        self.opts = final_opts
        self.queue = queue
        self.queueName = getattr(queue, "name", None)
        self.delay = opts.get("delay", 0)
        self.priority = opts.get("priority", 0)
        self.attempts = opts.get("attempts", 1)
        self.attemptsMade = 0
        self.attemptsStarted = 0
        self.stalledCounter = 0
        self.data = data
        self.removeOnComplete = opts.get("removeOnComplete", True)
        self.removeOnFail = opts.get("removeOnFail", False)
        self.processedOn = 0
        self.finishedOn = 0
        self.returnvalue = None
        self.deferredFailure = None
        self.failedReason = None
        self.repeatJobKey = None
        self.token: Optional[str] = None
        parent = opts.get("parent")
        self.parentKey = get_parent_key(parent)
        self.parent = {"id": parent.get("id"), "queueKey": parent.get("queue")} if parent else None

        # Validate mutually exclusive parent-related options
        exclusive_options = [
            'removeDependencyOnFailure',
            'failParentOnFailure',
            'continueParentOnFailure',
            'ignoreDependencyOnFailure',
        ]
        enabled_exclusive_options = [opt for opt in exclusive_options if opts.get(opt)]

        if len(enabled_exclusive_options) > 1:
            options_list = ', '.join(enabled_exclusive_options)
            raise ValueError(f"The following options cannot be used together: {options_list}")

        # Add parent-related options to the parent object if they exist
        if self.parent:
            if opts.get("failParentOnFailure"):
                self.parent["fpof"] = True
            if opts.get("removeDependencyOnFailure"):
                self.parent["rdof"] = True
            if opts.get("ignoreDependencyOnFailure"):
                self.parent["idof"] = True
            if opts.get("continueParentOnFailure"):
                self.parent["cpof"] = True

        self.stacktrace: List[str] = []

        # Extract deduplication ID from options
        deduplication = opts.get("deduplication")
        self.deduplication_id = deduplication.get("id") if deduplication and isinstance(deduplication, dict) else None
        # Outcome of adding this job: "added", "deduplicated" or "duplicated".
        # None until the job has been added through a Queue/FlowProducer.
        self.add_status: Optional[str] = None
        # Route all datastore operations through the queue's backend.
        self.backend = queue.backend
        self.queueQualifiedName = queue.qualifiedName

    def updateData(self, data):
        self.data = data
        return self.backend.updateData(self.id, data)

    async def promote(self):
        await self.backend.promote(self.id)
        self.delay = 0

    async def retry(self, state: str = "failed", opts: dict = {}):
        """
        Attempts to retry the job. Only a job that has failed or completed can be retried.

        Args:
            state: The state of the job to retry ('failed' or 'completed')
            opts: Options for retrying the job
                - resetAttemptsMade: boolean - Resets attemptsMade counter to 0
                - resetAttemptsStarted: boolean - Resets attemptsStarted counter to 0
        
        Returns:
            A coroutine that resolves when the job has been successfully moved to the wait queue.
        
        Raises:
            Exception: If the job does not exist, is locked, or is not in the expected state.
        """            
        await self.backend.reprocessJob(self, state, opts)

        self.failedReason = None
        self.finishedOn = None
        self.processedOn = None
        self.returnvalue = None
        
        if opts.get("resetAttemptsMade"):
            self.attemptsMade = 0
        
        if opts.get("resetAttemptsStarted"):
            self.attemptsStarted = 0

    def getState(self):
        return self.backend.getState(self.id)

    async def changePriority(self, opts: dict):
        await self.backend.changePriority(self.id, opts.get("priority", 0), opts.get("lifo", False))
        self.priority = opts.get("priority", 0)

    def updateProgress(self, progress):
        self.progress = progress
        return self.backend.updateProgress(self.id, progress)

    async def remove(self, opts: dict = {}):
        removed = await self.backend.remove(self.id, opts.get("removeChildren", True))

        if not removed:
            raise Exception(f"Job {self.id} could not be removed because it is locked by another worker")

    def isCompleted(self):
        """
        Returns true if the job has completed.
        """
        return self.isInZSet('completed')

    def isFailed(self):
        """
        Returns true if the job has failed.
        """
        return self.isInZSet('failed')

    def isDelayed(self):
        """
        Returns true if the job is delayed.
        """
        return self.isInZSet('delayed')

    def isWaitingChildren(self):
        """
        Returns true if the job is waiting for children.
        """
        return self.isInZSet('waiting-children')

    def isActive(self):
        """
        Returns true if the job is active.
        """
        return self.isInList('active')

    async def isWaiting(self):
        return ( await self.isInList('wait') or await self.isInList('paused'))

    async def isInZSet(self, set: str):
        return await self.backend.isJobInState(set, self.id)

    async def isInList(self, list_name: str) -> bool:
        return await self.backend.isJobInState(list_name, self.id)

    async def moveToCompleted(self, return_value, token:str, fetchNext:bool = False):
        self.returnvalue = return_value

        move_result = await self.backend.moveToCompleted(
                    self, return_value, self.opts.get("removeOnComplete", False),
                    token, fetchNext
                )
        self.finishedOn = move_result["finishedOn"]
        self.attemptsMade = self.attemptsMade + 1

        return move_result["result"]

    async def moveToFailed(self, err, token:str, fetchNext:bool = False):
        error_message = str(err)
        self.failedReason = error_message

        move_to_failed = False
        finished_on = 0
        delay = 0

        self.updateStacktrace()
        fields_to_update = {
            'failedReason': self.failedReason,
            'stacktrace': json.dumps(self.stacktrace, separators=(',', ':'), allow_nan=False)
        }

        result = None
        if (self.attemptsMade + 1) < self.opts.get('attempts') and not self.discarded and not isinstance(err, UnrecoverableError):
            delay = await Backoffs.calculate(
                self.opts.get('backoff'), self.attemptsMade + 1,
                err, self, self.queue.opts.get("settings") and self.queue.opts['settings'].get("backoffStrategy")
                )
            if delay == -1:
                move_to_failed = True
            elif delay:
                result = await self.backend.moveToDelayed(
                    self.id,
                    round(time.time() * 1000),
                    delay,
                    token,
                    {
                        "fieldsToUpdate": fields_to_update,
                        "fetchNext": fetchNext,
                        "workerOpts": self.queue.opts,
                    }
                )
            else:
                result = await self.backend.retryJob(
                    self.id,
                    self.opts.get("lifo", False),
                    token,
                    {
                        "fieldsToUpdate": fields_to_update
                    }
                )
        else:
            move_to_failed = True

        if move_to_failed:
            move_result = await self.backend.moveToFailed(
                self, error_message, self.opts.get("removeOnFail", False),
                token, fetchNext, fields_to_update
            )
            result = move_result["result"]
            finished_on = move_result["finishedOn"]

        if finished_on and type(finished_on) == int:
            self.finishedOn = finished_on

        if delay and type(delay) == int:
            self.delay = delay

        self.attemptsMade = self.attemptsMade + 1

        return result

    async def log(self, logRow: str) -> int:
        return await Job.addJobLog(self.queue, self.id, logRow, self.opts.get("keepLogs", 0))

    def updateStacktrace(self):
        stacktrace = traceback.format_exc()
        stackTraceLimit = self.opts.get("stackTraceLimit")

        if stacktrace:
            self.stacktrace.append(stacktrace)
            if self.opts.get("stackTraceLimit") == 0:
                self.stacktrace = []
            elif self.opts.get("stackTraceLimit"):
                self.stacktrace = self.stacktrace[-stackTraceLimit:]

    async def moveToDelayed(self, timestamp: int, token: str):
        """
        Moves the job to the delay set. Only allowed while the job is active, i.e.
        called from inside a processor, and a DelayedError must be raised afterwards
        so that the worker does not try to complete or fail the job.

        @param timestamp: timestamp when the job should be moved back to "wait"
        @param token: token to check job is locked by current worker
        """
        now = round(time.time() * 1000)
        delay = timestamp - now if timestamp > now else 0

        await self.backend.moveToDelayed(self.id, now, delay, token, {"skipAttempt": True})

        self.delay = delay

    async def moveToWaitingChildren(self, token, opts:dict) -> bool | None:
        return await self.backend.moveToWaitingChildren(self.id, token, opts)

    async def moveToWait(self, token: str = "0") -> int:
        """
        Moves the job back to the wait state without consuming an attempt.
        Used by the worker when a processor raises a RateLimitError.

        @param token: token to check job is locked by current worker
        @returns the ttl (ms) of the current rate limit, or 0.
        """
        return await self.backend.moveJobFromActiveToWait(self.id, token)

    async def getChildrenValues(self) -> dict[str, Any]:
        results = await self.backend.getProcessedChildrenValues(self.id)
        return parse_json_string_values(results)

    async def getIgnoredChildrenFailures(self) -> dict[str, str]:
        """
        Get the failure reasons of the children of this job that failed
        while using the `ignoreDependencyOnFailure` option.

        @returns an object with the child job keys and their failed reasons.
        """
        return await self.backend.getIgnoredChildrenFailures(self.id)

    async def getDependencies(self, opts: Optional[dict] = None) -> dict:
        """
        Get this job's children grouped by status: "processed" (key ->
        return value), "unprocessed" (keys), "ignored" (key -> failed
        reason) and "failed" (keys).

        Pass any of those categories as `{"cursor": int, "count": int}` in
        `opts` to fetch a single page of only those categories; the result
        then also includes the cursor for the next page of each category
        (e.g. "nextProcessedCursor", 0 when there are no more pages).
        """
        return await self.backend.getDependencies(self.id, opts)

    @staticmethod
    def fromJSON(queue: Queue, rawData: dict, jobId: str | None = None) -> Job:
        """
        Instantiates a Job from a JobJsonRaw object (coming from a deserialized JSON object)

        @param queue: the queue where the job belongs to.
        @param json: the plain object containing the job.
        @param jobId: an optional job id (overrides the id coming from the JSON object)
        """
        data = json.loads(rawData.get("data", '{}'))
        opts = optsFromJSON(json.loads(rawData.get("opts", '{}')))

        job = Job(queue, rawData.get("name"), data, opts)
        job.id = jobId or rawData.get("id", b'').decode("utf-8")

        job.progress = json.loads(rawData.get("progress",  '0'))
        job.delay = int(rawData.get("delay", "0"))
        job.priority = int(rawData.get("priority", "0"))
        job.timestamp = int(rawData.get("timestamp", "0"))

        if rawData.get("finishedOn"):
            job.finishedOn = int(rawData.get("finishedOn"))

        if rawData.get("processedOn"):
            job.processedOn = int(rawData.get("processedOn"))

        if rawData.get("rjk"):
            job.repeatJobKey = rawData.get("rjk")

        if rawData.get("ats"):
            job.attemptsStarted = int(rawData.get("ats"))

        if rawData.get("failedReason"):
            job.failedReason = rawData.get("failedReason")

        job.attemptsMade = int(rawData.get("attemptsMade") or rawData.get("atm") or "0")

        job.stalledCounter = int(rawData.get("stc") or "0")

        if rawData.get("defa"):
            job.deferredFailure = rawData.get("defa")

        returnvalue = rawData.get("returnvalue")
        if type(returnvalue) == str:
            job.returnvalue = getReturnValue(returnvalue)

        job.stacktrace = json.loads(rawData.get("stacktrace", "[]"))

        if rawData.get("parentKey"):
            job.parentKey = rawData.get("parentKey")

        if rawData.get("parent"):
            job.parent = json.loads(rawData.get("parent"))

        return job

    @staticmethod
    async def fromId(queue: Queue, jobId: str) -> Job | None:
        raw_data = await queue.backend.getJobData(jobId)
        if raw_data:
            return Job.fromJSON(queue, raw_data, jobId)

    @staticmethod
    async def addJobLog(queue: Queue, jobId: str, logRow: str, keepLogs: int = 0) -> int:
        return await queue.backend.addLog(jobId, logRow, keepLogs)

def optsFromJSON(rawOpts: dict) -> dict:
    # opts = json.loads(rawOpts)
    opts = rawOpts

    option_entries = opts.items()

    options = {}
    for item in option_entries:
        attribute_name = item[0]
        value = item[1]
        if attribute_name in optsDecodeMap:
            options[optsDecodeMap[attribute_name]] = value
        else:
            options[attribute_name] = value

    return options


def getReturnValue(value: Any):
    try:
        return json.loads(value)
    except Exception as err:
        return value
