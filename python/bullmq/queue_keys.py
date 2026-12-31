import re

# Names of the keys that a queue stores next to its job hashes. A job is stored
# at `<prefix>:<queue>:<jobId>`, so a custom job id must never match one of them.
RESERVED_JOB_IDS = frozenset([
    "active", "wait", "waiting-children", "paused", "id", "delayed",
    "prioritized", "stalled-check", "completed", "failed", "stalled", "repeat",
    "limiter", "meta", "events", "pc", "marker", "priority",
])


def validate_job_id(job_id) -> None:
    """
    Raises a ValueError if a custom job id would share its key with one of the
    queue's own keys. Ids starting with `repeat:` are only accepted in the form
    used by job schedulers, `repeat:<schedulerId>:<timestamp in ms>`.
    """
    if not job_id:
        return

    # Read the stored text of str subclasses, such as string enums, whose own
    # __str__ can differ from the id that is sent to the datastore.
    job_id = str.__str__(job_id) if isinstance(job_id, str) else str(job_id)
    if (
        job_id in RESERVED_JOB_IDS
        or job_id.startswith(("metrics:", "de:", "dn:"))
        or (job_id.startswith("repeat:")
            and not re.fullmatch(r"repeat:[^:]*:[0-9]{13}", job_id))
    ):
        raise ValueError(f"Custom Id cannot be a reserved name: {job_id}")


class QueueKeys:
    """
    This class handles all keys parser logic.
    """

    def __init__(self, prefix: str = 'bull') -> None:
        self.prefix = prefix

    def getKeys(self, name: str) -> dict[str, str]:
        names = ["", "active", "wait", "waiting-children", "paused", "completed", "failed", "delayed", "repeat",
                 "stalled", "limiter", "prioritized", "id", "stalled-check", "meta", "pc", "events", "marker", "de"]
        keys = {}
        for name_type in names:
            keys[name_type] = self.toKey(name, name_type)

        return keys

    def toKey(self, name: str, name_type: str) -> str:
        return f"{self.getQueueQualifiedName(name)}:{name_type}"

    def getQueueQualifiedName(self, name: str) -> str:
        return f"{self.prefix}:{name}"
